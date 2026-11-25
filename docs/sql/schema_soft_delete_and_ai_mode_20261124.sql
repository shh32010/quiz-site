-- 2026-11-24：软删除（deleted_at）跨层一致性加固 & AI 引导模式 guide_v2 约束扩充
-- 1. ai_explain_cache.mode 检查约束新增 guide_v2（隔离早期含官方解析的历史 guide 缓存）
-- 2. submit_answer：
--    - 校验会话 s.deleted_at is null
--    - practice_answer UPSERT 冲突更新时显式置 deleted_at = null
--    - wrong_question 答对分支过滤 deleted_at is null
--    - wrong_question 答错分支：若原行处于已清空软删态（deleted_at is not null），重置 wrong_count = 1 并置 deleted_at = null
-- 3. revive_wrong_question：软删错题再次答错恢复时同步重置 wrong_count = 1
-- 4. get_answer / finish_session / pick_questions_for_user：统一补齐 deleted_at is null 过滤口径

BEGIN;

-- 1) 扩充 ai_explain_cache 模式检查约束，支持无解析安全引导缓存键 guide_v2
ALTER TABLE public.ai_explain_cache
  DROP CONSTRAINT IF EXISTS ai_explain_cache_mode_check;

ALTER TABLE public.ai_explain_cache
  ADD CONSTRAINT ai_explain_cache_mode_check
  CHECK ((mode)::text = ANY ((ARRAY[
    'explain'::character varying,
    'socratic'::character varying,
    'guide'::character varying,
    'guide_v2'::character varying,
    'variant'::character varying
  ])::text[]));

-- 2) 升级错题软删恢复触发器：从软删态恢复时重置累计错次为 1
CREATE OR REPLACE FUNCTION public.revive_wrong_question()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
begin
  if old.deleted_at is not null and new.last_wrong_at is distinct from old.last_wrong_at then
    new.deleted_at := null;
    new.wrong_count := 1;
  elsif new.last_wrong_at is distinct from old.last_wrong_at then
    new.deleted_at := null;
  end if;
  return new;
end $function$;

-- 3) 升级登录判分函数 submit_answer
CREATE OR REPLACE FUNCTION public.submit_answer(p_session bigint, p_question integer, p_answer text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_user uuid := auth.uid();
  s practice_session%rowtype;
  q t_question%rowtype;
  v_ans text := upper(regexp_replace(coalesce(p_answer, ''), '[^A-Za-z]', '', 'g'));
  v_cor text;
  v_full boolean := false;
  got numeric := 0;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  select * into s from practice_session where id = p_session and deleted_at is null;
  if not found or s.user_id <> v_user then raise exception '会话无效'; end if;
  if s.finished_at is not null then raise exception '会话已结束'; end if;

  select * into q from t_question where id = p_question and not deleted;
  if not found then raise exception '题目不存在或已下架'; end if;

  v_cor := upper(regexp_replace(coalesce(q.correct, ''), '[^A-Za-z]', '', 'g'));

  if q.question_type in (1, 3) then
    v_full := (v_ans <> '' and v_ans = v_cor);
    got := case when v_full then q.score else 0 end;
  elsif q.question_type = 2 then
    declare
      ans_arr text[] := (select coalesce(array_agg(c order by c), '{}') from unnest(string_to_array(v_ans, null)) c);
      cor_arr text[] := (select coalesce(array_agg(c order by c), '{}') from unnest(string_to_array(v_cor, null)) c);
    begin
      if coalesce(array_length(ans_arr, 1), 0) = 0 then
        v_full := false; got := 0;
      elsif ans_arr = cor_arr then
        v_full := true; got := q.score;
      elsif ans_arr <@ cor_arr then
        v_full := false; got := floor(q.score / 2.0);
      else
        v_full := false; got := 0;
      end if;
    end;
  else
    declare
      cor_parts text[] := string_to_array(coalesce(q.correct, ''), '；');
      ans_parts text[] := string_to_array(coalesce(p_answer, ''), '；');
      n int := greatest(coalesce(array_length(cor_parts, 1), 1), 1);
      m int := 0;
    begin
      if coalesce(array_length(ans_parts, 1), 1) <> n then
        ans_parts := regexp_split_to_array(coalesce(p_answer, ''), '[；\r\n]+');
      end if;
      if coalesce(array_length(ans_parts, 1), 1) = n then
        for i in 1 .. n loop
          if norm_text(ans_parts[i]) <> '' and exists (
               select 1 from unnest(string_to_array(cor_parts[i], '¦')) alt
                where norm_text(alt) = norm_text(ans_parts[i])
             ) then
            m := m + 1;
          end if;
        end loop;
      end if;
      got := round(greatest(q.score, 0)::numeric * m / n);
      v_full := (m = n and m > 0);
    end;
  end if;

  insert into practice_answer (session_id, user_id, question_id, user_answer, is_correct, score_got)
  values (p_session, v_user, p_question, p_answer, v_full, got::smallint)
  on conflict (session_id, question_id) do update
    set user_answer = excluded.user_answer,
        is_correct = excluded.is_correct,
        score_got = excluded.score_got,
        answered_at = now(),
        deleted_at = null;

  if v_full then
    update wrong_question
       set streak_correct = wrong_question.streak_correct + 1,
           next_review_at = now() + interval '3 days',
           resolved = (wrong_question.streak_correct + 1 >= 2)
     where user_id = v_user
       and question_id = p_question
       and not resolved
       and deleted_at is null;
  else
    insert into wrong_question (user_id, question_id)
    values (v_user, p_question)
    on conflict (user_id, question_id) do update
      set wrong_count = case when wrong_question.deleted_at is not null then 1 else wrong_question.wrong_count + 1 end,
          last_wrong_at = now(),
          next_review_at = now() + interval '1 day',
          streak_correct = 0,
          resolved = false,
          deleted_at = null;
  end if;

  return jsonb_build_object('is_correct', v_full, 'score_got', got, 'max_score', q.score);
end $function$;

-- 4) 升级受控复盘函数 get_answer：过滤已软删的会话与作答记录
CREATE OR REPLACE FUNCTION public.get_answer(p_session bigint, p_question integer)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_user uuid := auth.uid();
  q t_question%rowtype;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  if not exists (
    select 1 from practice_answer a
    join practice_session s on s.id = a.session_id
    where a.session_id = p_session
      and a.question_id = p_question
      and s.user_id = v_user
      and a.deleted_at is null
      and s.deleted_at is null
  ) then
    raise exception '仅可复盘本会话中已作答的题目';
  end if;
  select * into q from t_question where id = p_question;
  return jsonb_build_object('correct', replace(q.correct, '¦', ' 或 '), 'analysis', q.analysis);
end $function$;

-- 5) 升级交卷函数 finish_session：统一过滤软删态
CREATE OR REPLACE FUNCTION public.finish_session(p_session bigint, p_total_score integer DEFAULT NULL::integer)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_user uuid := auth.uid();
  s practice_session%rowtype;
  v_n int; v_sc int; v_cc int; v_tot int;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  select * into s from practice_session where id = p_session and deleted_at is null;
  if not found or s.user_id <> v_user then raise exception '会话无效'; end if;
  if s.finished_at is not null then raise exception '会话已结束'; end if;

  select count(*), coalesce(sum(a.score_got), 0), count(*) filter (where a.is_correct),
         coalesce(sum(q.score), 0)
    into v_n, v_sc, v_cc, v_tot
    from practice_answer a join t_question q on q.id = a.question_id
   where a.session_id = p_session and a.deleted_at is null;

  update practice_session
     set finished_at = now(), score = v_sc,
         total_score = coalesce(p_total_score, v_tot),
         correct_count = v_cc, question_count = v_n,
         elapsed_sec = extract(epoch from (now() - s.started_at))::int
   where id = p_session;

  return jsonb_build_object('score', v_sc, 'total_score', coalesce(p_total_score, v_tot),
                            'correct_count', v_cc, 'question_count', v_n);
end $function$;

-- 6) 升级全站随机组卷抽题函数：补齐 pa.deleted_at is null，与章节随机组卷统一“优先抽未做题”口径
CREATE OR REPLACE FUNCTION public.pick_questions_for_user(
  p_user uuid,
  p_subject integer,
  p_type integer,
  p_codes text[],
  p_count integer,
  p_difficult integer DEFAULT NULL::integer,
  p_exclude integer[] DEFAULT NULL::integer[]
) RETURNS SETOF integer
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
  with recursive sub as (
    select id from t_chapter where not deleted and code = any(p_codes)
    union all
    select c.id from t_chapter c join sub s on c.parent_id = s.id where not c.deleted
  )
  select q.id
  from t_question q
  join sub on sub.id = q.chapter_id
  where q.subject_id = p_subject
    and q.question_type = p_type
    and not q.deleted
    and q.review_status = 'ok'
    and (p_difficult is null or q.difficult = p_difficult)
    and q.score = case
      when p_subject = 4 then case p_type
        when 3 then 1 when 1 then 2 when 2 then 2 when 4 then 2 else q.score end
      when p_subject = 5 then case p_type
        when 3 then 1 when 1 then 2 when 4 then 2 when 5 then 6 else q.score end
      else q.score end
    and (p_exclude is null or q.id <> all(p_exclude))
  order by
    exists (
      select 1 from practice_answer pa
       where pa.user_id = p_user and pa.question_id = q.id and pa.deleted_at is null
    ) asc,
    random()
  limit greatest(p_count, 0);
$function$;

-- 7) 事务内自检断言
DO $$
DECLARE
  v_def text;
BEGIN
  SELECT pg_get_constraintdef(oid) INTO v_def
    FROM pg_constraint
   WHERE conname = 'ai_explain_cache_mode_check';
  IF v_def IS NULL OR position('guide_v2' in v_def) = 0 THEN
    RAISE EXCEPTION '自检失败：ai_explain_cache_mode_check 未包含 guide_v2';
  END IF;
END $$;

COMMIT;
