-- ============================================================================
-- 第二轮深度审查 P0/P1 安全与并发加固迁移（2026-12-12）
-- 1. finish_session：practice_session 加 FOR UPDATE 行锁，已结束会话幂等返回原结果，防并发双交卷；
-- 2. submit_answer：practice_session 加 FOR UPDATE 行锁；同会话已答题目禁止覆盖改分与重复累加错题；
--    修复多空填空/综合题判分（防尾换行/空行吞并误判，兼容半角分号且保护单空代码分号）；统一 coalesce(q.score, 0)；
-- 3. judge_answer：保持 STABLE 属性并同步修复多空填空/综合题判分与空分值保护；
-- 4. _admin_apply_question_change：
--    - 多空分号防呆覆盖题型 4 与 5；
--    - 设为 quarantined 时同步清除未完结会话的 session_question，消除卡死与分母虚高；
--    - 重算前按 id 排序锁受影响会话防并发交卷脏数据；兼容无 session_question 的早期历史会话；
-- 5. submit_feedback：增加用户级 pg_advisory_xact_lock 防并发绕过 20 条/天上限，校验内容非空与题号存在；
-- 6. email_verification_token：补充 lower(email), created_at DESC 索引以支撑目标邮箱防轰炸冷却。
-- ============================================================================

BEGIN;

-- 1. 受控题目变更内部函数（保持原签名）
CREATE OR REPLACE FUNCTION public._admin_apply_question_change(
    p_admin_id uuid,
    p_question_id integer,
    p_stem text,
    p_option_json text,
    p_correct text,
    p_analysis text,
    p_question_type smallint,
    p_blank_count smallint,
    p_score smallint,
    p_review_status text,
    p_qc_grade text,
    p_force_reset boolean,
    p_reason text,
    p_action text
) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
DECLARE
    v_old public.t_question%ROWTYPE;
    v_stem text := btrim(coalesce(p_stem, ''));
    v_opt text := nullif(btrim(coalesce(p_option_json, '')), '');
    v_correct text := btrim(coalesce(p_correct, ''));
    v_analysis text := nullif(btrim(coalesce(p_analysis, '')), '');
    v_status text := btrim(coalesce(p_review_status, 'ok'));
    v_qc text := nullif(btrim(coalesce(p_qc_grade, '')), '');
    v_reason text := btrim(coalesce(p_reason, ''));
    v_parsed_opt jsonb;
    v_judge_changed boolean;
    v_old_opt jsonb;
    v_opt_changed boolean;
    v_sessions bigint[] := '{}';
    v_ans_cleared integer := 0;
    v_wrong_cleared integer := 0;
    v_sess_recalc integer := 0;
    v_ai_cleared integer := 0;
    v_audit_id bigint;
    v_before jsonb;
    v_after jsonb;
    v_summary text;
BEGIN
    -- 二次强校验管理员身份与未封禁状态
    IF p_admin_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.profiles
         WHERE id = p_admin_id AND role = 'admin' AND NOT coalesce(disabled, false)
    ) THEN
        RAISE EXCEPTION '无有效管理员权限' USING ERRCODE = '42501';
    END IF;

    IF v_stem = '' THEN
        RAISE EXCEPTION '题干不能为空' USING ERRCODE = 'P0001';
    END IF;
    IF v_correct = '' THEN
        RAISE EXCEPTION '标准答案不能为空' USING ERRCODE = 'P0001';
    END IF;
    IF p_question_type IS NULL OR p_question_type < 1 OR p_question_type > 5 THEN
        RAISE EXCEPTION '题型编号必须在 1~5 之间' USING ERRCODE = 'P0001';
    END IF;
    IF p_score IS NULL OR p_score < 1 OR p_score > 50 THEN
        RAISE EXCEPTION '分值必须在 1~50 之间' USING ERRCODE = 'P0001';
    END IF;
    IF p_blank_count IS NOT NULL AND (p_blank_count < 0 OR p_blank_count > 20) THEN
        RAISE EXCEPTION '填空数量必须在 0~20 之间' USING ERRCODE = 'P0001';
    END IF;
    IF p_question_type IN (4, 5) AND coalesce(p_blank_count, 0) > 1
       AND v_correct ~ E'[\r\n]' AND position('；' in v_correct) = 0 THEN
        RAISE EXCEPTION '多空填空题标准答案请使用中文分号「；」分隔，而非换行' USING ERRCODE = 'P0001';
    END IF;
    IF v_status NOT IN ('ok', 'quarantined') THEN
        RAISE EXCEPTION '审核状态仅支持 ok 或 quarantined' USING ERRCODE = 'P0001';
    END IF;
    IF v_qc IS NOT NULL AND length(v_qc) > 32 THEN
        RAISE EXCEPTION '质检标记过长' USING ERRCODE = 'P0001';
    END IF;

    IF v_opt IS NOT NULL THEN
        BEGIN
            v_parsed_opt := v_opt::jsonb;
        EXCEPTION WHEN OTHERS THEN
            RAISE EXCEPTION '选项 JSON 格式不合法' USING ERRCODE = 'P0001';
        END;
        IF p_question_type IN (1, 2) AND jsonb_typeof(v_parsed_opt) <> 'object' THEN
            RAISE EXCEPTION '单选/多选题选项必须为 JSON 对象' USING ERRCODE = 'P0001';
        END IF;
    ELSIF p_question_type IN (1, 2) THEN
        RAISE EXCEPTION '单选/多选题必须提供选项' USING ERRCODE = 'P0001';
    END IF;

    SELECT * INTO v_old
      FROM public.t_question
     WHERE id = p_question_id AND NOT deleted
     FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION '题目不存在或已删除' USING ERRCODE = 'P0001';
    END IF;

    IF v_old.is_golden THEN
        RAISE EXCEPTION '金标题目受保护，禁止后台在线修改' USING ERRCODE = '42501';
    END IF;

    v_before := jsonb_build_object(
        'stem', v_old.stem,
        'optionJson', v_old.option_json,
        'correct', v_old.correct,
        'analysis', v_old.analysis,
        'questionType', v_old.question_type,
        'blankCount', v_old.blank_count,
        'score', v_old.score,
        'reviewStatus', v_old.review_status,
        'qcGrade', v_old.qc_grade
    );

    -- 选项按 jsonb 语义比较（忽略键序与空白差异）；旧值不是合法 JSON 时退回文本比较
    BEGIN
        v_old_opt := nullif(btrim(coalesce(v_old.option_json, '')), '')::jsonb;
        v_opt_changed := v_old_opt IS DISTINCT FROM v_parsed_opt;
    EXCEPTION WHEN OTHERS THEN
        v_opt_changed := nullif(btrim(coalesce(v_old.option_json, '')), '') IS DISTINCT FROM v_opt;
    END;

    -- 智能识别判分实质变更（答案、选项、题型、空数、分值或转入隔离池）
    v_judge_changed := (btrim(coalesce(v_old.correct, '')) IS DISTINCT FROM v_correct)
                    OR v_opt_changed
                    OR (v_old.question_type IS DISTINCT FROM p_question_type)
                    OR (coalesce(v_old.blank_count, 0) IS DISTINCT FROM coalesce(p_blank_count, 0))
                    OR (v_old.score IS DISTINCT FROM p_score)
                    OR (v_old.review_status <> 'quarantined' AND v_status = 'quarantined')
                    OR coalesce(p_force_reset, false);

    UPDATE public.t_question
       SET stem = v_stem,
           option_json = v_opt,
           correct = v_correct,
           analysis = v_analysis,
           question_type = p_question_type,
           blank_count = p_blank_count,
           score = p_score,
           review_status = v_status,
           qc_grade = v_qc
     WHERE id = p_question_id;

    IF v_judge_changed THEN
        SELECT coalesce(array_agg(DISTINCT sid), '{}')
          INTO v_sessions
          FROM (
              SELECT session_id AS sid
                FROM public.practice_answer
               WHERE question_id = p_question_id
              UNION
              SELECT sq.session_id AS sid
                FROM public.session_question sq
                JOIN public.practice_session s ON s.id = sq.session_id
               WHERE sq.question_id = p_question_id
                 AND s.finished_at IS NOT NULL
                 AND s.deleted_at IS NULL
          ) affected;

        -- 先按会话 ID 升序锁定全部受影响会话，防止与交卷/答题并发产生脏结算或死锁
        IF cardinality(v_sessions) > 0 THEN
            PERFORM 1
              FROM public.practice_session s
             WHERE s.id = ANY(v_sessions)
             ORDER BY s.id
             FOR UPDATE;
        END IF;

        DELETE FROM public.practice_answer WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_ans_cleared = ROW_COUNT;

        DELETE FROM public.wrong_question WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_wrong_cleared = ROW_COUNT;

        -- 若题目转入隔离池，必须连同未完结会话中的题位一并清除，避免练习死循环与分母虚高
        IF v_status = 'quarantined' THEN
            DELETE FROM public.session_question
             WHERE question_id = p_question_id;
        ELSE
            DELETE FROM public.session_question sq
             USING public.practice_session s
             WHERE sq.session_id = s.id
               AND sq.question_id = p_question_id
               AND s.finished_at IS NOT NULL;
        END IF;

        IF cardinality(v_sessions) > 0 THEN
            UPDATE public.practice_session s
               SET score = sub.sc,
                   correct_count = sub.cc,
                   question_count = CASE
                       WHEN EXISTS (SELECT 1 FROM public.session_question sq0 WHERE sq0.session_id = s.id) THEN
                           coalesce((
                               SELECT count(*)::integer
                                 FROM public.session_question sq
                                 JOIN public.t_question q2 ON q2.id = sq.question_id
                                WHERE sq.session_id = s.id
                                  AND NOT q2.deleted
                                  AND q2.review_status = 'ok'
                           ), 0)
                       ELSE
                           sub.ans_cnt
                   END,
                   total_score = CASE
                       WHEN EXISTS (SELECT 1 FROM public.session_question sq0 WHERE sq0.session_id = s.id) THEN
                           coalesce((
                               SELECT sum(coalesce(q2.score, 0))::integer
                                 FROM public.session_question sq
                                 JOIN public.t_question q2 ON q2.id = sq.question_id
                                WHERE sq.session_id = s.id
                                  AND NOT q2.deleted
                                  AND q2.review_status = 'ok'
                           ), 0)
                       ELSE
                           sub.ans_total_score
                   END
              FROM (
                   SELECT sid,
                          coalesce(sum(a.score_got), 0)::integer AS sc,
                          count(a.id) FILTER (WHERE a.is_correct)::integer AS cc,
                          count(a.id)::integer AS ans_cnt,
                          coalesce(sum(coalesce(qa.score, 0)), 0)::integer AS ans_total_score
                     FROM unnest(v_sessions) AS sid
                     LEFT JOIN public.practice_answer a ON a.session_id = sid AND a.deleted_at IS NULL
                     LEFT JOIN public.t_question qa ON qa.id = a.question_id
                    GROUP BY sid
              ) sub
             WHERE s.id = sub.sid
               AND s.finished_at IS NOT NULL
               AND s.deleted_at IS NULL;
            GET DIAGNOSTICS v_sess_recalc = ROW_COUNT;
        END IF;
    END IF;

    -- 无论是否改动标准答案，始终淘汰该题持久化的 AI 解析缓存，避免旧讲解误导
    DELETE FROM public.ai_explain_cache WHERE question_id = p_question_id;
    GET DIAGNOSTICS v_ai_cleared = ROW_COUNT;

    v_after := jsonb_build_object(
        'stem', v_stem,
        'optionJson', v_opt,
        'correct', v_correct,
        'analysis', v_analysis,
        'questionType', p_question_type,
        'blankCount', p_blank_count,
        'score', p_score,
        'reviewStatus', v_status,
        'qcGrade', v_qc,
        'judgeChanged', v_judge_changed,
        'answersCleared', v_ans_cleared,
        'wrongCleared', v_wrong_cleared,
        'sessionsRecalculated', v_sess_recalc,
        'aiCacheCleared', v_ai_cleared
    );

    v_summary := CASE
        WHEN p_action = 'question.rollback' THEN
            format('回滚题目 #%s%s', p_question_id, CASE WHEN v_reason <> '' THEN '：' || v_reason ELSE '' END)
        ELSE
            format('在线快修题目 #%s（状态=%s%s）%s',
                   p_question_id,
                   v_status,
                   CASE WHEN v_judge_changed THEN '，已重算作答' ELSE '，仅文本润色' END,
                   CASE WHEN v_reason <> '' THEN '：' || v_reason ELSE '' END)
    END;

    INSERT INTO public.admin_audit_log (
        admin_id, action, target_type, target_id, summary, before_json, after_json
    ) VALUES (
        p_admin_id, p_action, 'question', p_question_id::text, v_summary, v_before, v_after
    ) RETURNING id INTO v_audit_id;

    RETURN jsonb_build_object(
        'ok', true,
        'auditId', v_audit_id,
        'questionId', p_question_id,
        'judgeChanged', v_judge_changed,
        'answersCleared', v_ans_cleared,
        'wrongCleared', v_wrong_cleared,
        'sessionsRecalculated', v_sess_recalc,
        'aiCacheCleared', v_ai_cleared
    );
END;
$$;

-- 2. 交卷函数：FOR UPDATE 行锁 + 幂等返回已完结结果
CREATE OR REPLACE FUNCTION public.finish_session(
    p_session bigint,
    p_total_score integer DEFAULT NULL::integer
) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
declare
  v_user uuid := auth.uid();
  s practice_session%rowtype;
  v_n int; v_sc int; v_cc int; v_tot int;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  select * into s from practice_session where id = p_session and deleted_at is null for update;
  if not found or s.user_id <> v_user then raise exception '会话无效'; end if;
  if s.finished_at is not null then
    return jsonb_build_object(
      'score', coalesce(s.score, 0),
      'total_score', coalesce(s.total_score, 0),
      'correct_count', coalesce(s.correct_count, 0),
      'question_count', coalesce(s.question_count, 0)
    );
  end if;

  select count(*), coalesce(sum(coalesce(a.score_got, 0)), 0), count(*) filter (where a.is_correct),
         coalesce(sum(coalesce(q.score, 0)), 0)
    into v_n, v_sc, v_cc, v_tot
    from practice_answer a join t_question q on q.id = a.question_id
   where a.session_id = p_session and a.deleted_at is null;

  update practice_session
     set finished_at = now(), score = v_sc,
         total_score = coalesce(p_total_score, v_tot),
         correct_count = v_cc, question_count = v_n,
         elapsed_sec = extract(epoch from (now() - s.started_at))::int
   where id = p_session and finished_at is null;

  return jsonb_build_object('score', v_sc, 'total_score', coalesce(p_total_score, v_tot),
                            'correct_count', v_cc, 'question_count', v_n);
end $$;

-- 3. 游客/随堂判分函数：STABLE + 空分值保护 + 多空填空换行/半角分号修复
CREATE OR REPLACE FUNCTION public.judge_answer(p_question integer, p_answer text) RETURNS jsonb
    LANGUAGE plpgsql
    STABLE
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
declare
  q t_question%rowtype;
  v_qscore integer;
  v_ans text := upper(regexp_replace(coalesce(p_answer, ''), '[^A-Za-z]', '', 'g'));
  v_cor text;
  v_full boolean := false;
  got numeric := 0;
begin
  select * into q from t_question where id = p_question and not deleted and review_status = 'ok';
  if not found then
    raise exception '题目不存在或已下架';
  end if;

  v_qscore := coalesce(q.score, 0);
  v_cor := upper(regexp_replace(coalesce(q.correct, ''), '[^A-Za-z]', '', 'g'));

  if q.question_type in (1, 3) then
    v_full := (v_ans <> '' and v_ans = v_cor);
    got := case when v_full then v_qscore else 0 end;
  elsif q.question_type = 2 then
    declare
      ans_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_ans, null)) c);
      cor_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_cor, null)) c);
    begin
      if coalesce(array_length(ans_arr, 1), 0) = 0 then
        v_full := false; got := 0;
      elsif ans_arr = cor_arr then
        v_full := true; got := v_qscore;
      elsif ans_arr <@ cor_arr then
        v_full := false; got := floor(v_qscore / 2.0);
      else
        v_full := false; got := 0;
      end if;
    end;
  else
    declare
      cor_parts text[] := string_to_array(coalesce(q.correct, ''), '；');
      n int := greatest(coalesce(array_length(cor_parts, 1), 1), 1);
      v_trimmed text := btrim(regexp_replace(coalesce(p_answer, ''), E'\r\n?', E'\n', 'g'), E' \t\r\n');
      ans_parts text[];
      m int := 0;
    begin
      if n = 1 then
        -- 单空题保护代码/表达式中的半角分号不被误拆
        ans_parts := array[v_trimmed];
      else
        ans_parts := string_to_array(v_trimmed, '；');
        -- 未用中文分号分隔满空时：按单个换行保留空行占位，或兼容半角英文分号
        if coalesce(array_length(ans_parts, 1), 0) <> n and position(E'\n' in v_trimmed) > 0 then
          ans_parts := string_to_array(v_trimmed, E'\n');
        end if;
        if coalesce(array_length(ans_parts, 1), 0) <> n and position(';' in v_trimmed) > 0 then
          ans_parts := string_to_array(v_trimmed, ';');
        end if;
      end if;
      if coalesce(array_length(ans_parts, 1), 0) = n then
        for i in 1 .. n loop
          -- 每个空可用 ¦ 分隔多个等价写法，命中任一即算对
          if norm_text(ans_parts[i]) <> '' and exists (
               select 1 from unnest(string_to_array(cor_parts[i], '¦')) alt
                where norm_text(alt) = norm_text(ans_parts[i])
             ) then
            m := m + 1;
          end if;
        end loop;
      end if;
      got := round(greatest(v_qscore, 0)::numeric * m / n);
      v_full := (m = n and m > 0);
    end;
  end if;

  return jsonb_build_object(
    'is_correct', v_full, 'score_got', got, 'max_score', v_qscore,
    'correct', replace(q.correct, '¦', ' 或 '), 'analysis', q.analysis);
end $$;

-- 4. 正式作答提交函数：行锁 + 禁同会话重复覆盖 + 统一填空/空分值判分
CREATE OR REPLACE FUNCTION public.submit_answer(p_session bigint, p_question integer, p_answer text) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
declare
  v_user uuid := auth.uid();
  s practice_session%rowtype;
  q t_question%rowtype;
  v_qscore integer;
  v_prev_correct boolean;
  v_prev_score smallint;
  v_ans text := upper(regexp_replace(coalesce(p_answer, ''), '[^A-Za-z]', '', 'g'));
  v_cor text;
  v_full boolean := false;
  got numeric := 0;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  select * into s from practice_session where id = p_session and deleted_at is null for update;
  if not found or s.user_id <> v_user then raise exception '会话无效'; end if;
  if s.finished_at is not null then raise exception '会话已结束'; end if;

  select * into q from t_question where id = p_question and not deleted and review_status = 'ok';
  if not found then raise exception '题目不存在或已下架'; end if;

  v_qscore := coalesce(q.score, 0);

  -- 同一未完结会话内已作答的题直接幂等返回原结果，禁止通过重复提交改分或刷爆错题本
  select a.is_correct, a.score_got
    into v_prev_correct, v_prev_score
    from practice_answer a
   where a.session_id = p_session
     and a.question_id = p_question
     and a.deleted_at is null;
  if found then
    return jsonb_build_object(
      'is_correct', coalesce(v_prev_correct, false),
      'score_got', coalesce(v_prev_score, 0),
      'max_score', v_qscore,
      'already_answered', true
    );
  end if;

  v_cor := upper(regexp_replace(coalesce(q.correct, ''), '[^A-Za-z]', '', 'g'));

  if q.question_type in (1, 3) then
    v_full := (v_ans <> '' and v_ans = v_cor);
    got := case when v_full then v_qscore else 0 end;
  elsif q.question_type = 2 then
    declare
      ans_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_ans, null)) c);
      cor_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_cor, null)) c);
    begin
      if coalesce(array_length(ans_arr, 1), 0) = 0 then
        v_full := false; got := 0;
      elsif ans_arr = cor_arr then
        v_full := true; got := v_qscore;
      elsif ans_arr <@ cor_arr then
        v_full := false; got := floor(v_qscore / 2.0);
      else
        v_full := false; got := 0;
      end if;
    end;
  else
    declare
      cor_parts text[] := string_to_array(coalesce(q.correct, ''), '；');
      n int := greatest(coalesce(array_length(cor_parts, 1), 1), 1);
      v_trimmed text := btrim(regexp_replace(coalesce(p_answer, ''), E'\r\n?', E'\n', 'g'), E' \t\r\n');
      ans_parts text[];
      m int := 0;
    begin
      if n = 1 then
        ans_parts := array[v_trimmed];
      else
        ans_parts := string_to_array(v_trimmed, '；');
        if coalesce(array_length(ans_parts, 1), 0) <> n and position(E'\n' in v_trimmed) > 0 then
          ans_parts := string_to_array(v_trimmed, E'\n');
        end if;
        if coalesce(array_length(ans_parts, 1), 0) <> n and position(';' in v_trimmed) > 0 then
          ans_parts := string_to_array(v_trimmed, ';');
        end if;
      end if;
      if coalesce(array_length(ans_parts, 1), 0) = n then
        for i in 1 .. n loop
          if norm_text(ans_parts[i]) <> '' and exists (
               select 1 from unnest(string_to_array(cor_parts[i], '¦')) alt
                where norm_text(alt) = norm_text(ans_parts[i])
             ) then
            m := m + 1;
          end if;
        end loop;
      end if;
      got := round(greatest(v_qscore, 0)::numeric * m / n);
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
        deleted_at = null
  where practice_answer.deleted_at is not null;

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

  return jsonb_build_object('is_correct', v_full, 'score_got', got, 'max_score', v_qscore);
end $$;

-- 5. 反馈提交函数：用户级并发锁 + 非空与题号存在校验
CREATE OR REPLACE FUNCTION public.submit_feedback(
    p_question integer,
    p_type character varying,
    p_content text DEFAULT NULL::text,
    p_screenshot character varying DEFAULT NULL::character varying
) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
declare
  v_user uuid := auth.uid();
  v_id bigint;
begin
  if v_user is null then raise exception '未登录' using errcode = '28000'; end if;
  if p_type not in ('answer', 'stem', 'option', 'image', 'other') then
    raise exception '反馈类型无效';
  end if;
  if btrim(coalesce(p_content, '')) = '' then
    raise exception '反馈内容不能为空';
  end if;
  if p_question is not null and not exists (
    select 1 from public.t_question where id = p_question and not deleted
  ) then
    raise exception '题目不存在或已删除';
  end if;
  perform pg_advisory_xact_lock(hashtextextended('feedback:' || v_user::text, 0));
  if (select count(*) from feedback where user_id = v_user and created_at > now() - interval '24 hours') >= 20 then
    raise exception '今日反馈次数已达上限（20 条/天）';
  end if;
  insert into feedback (user_id, question_id, type, content, screenshot_url)
  values (v_user, p_question, p_type, left(p_content, 2000), left(p_screenshot, 512))
  returning id into v_id;
  return jsonb_build_object('ok', true, 'id', v_id);
end $$;

-- 6. 会话复盘函数：校验会话未软删、过滤已软删作答、并替换备选答案分隔符
CREATE OR REPLACE FUNCTION public.get_session_review(p_session bigint)
    RETURNS TABLE(question_id integer, correct text, analysis text)
    LANGUAGE plpgsql
    STABLE
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
declare
  v_user uuid := auth.uid();
begin
  if v_user is null then
    raise exception '未登录' using errcode = '28000';
  end if;
  if not exists (
    select 1 from practice_session s
     where s.id = p_session and s.user_id = v_user and s.deleted_at is null
  ) then
    raise exception '会话无效';
  end if;
  return query
    select q.id, replace(q.correct, '¦', ' 或 '), q.analysis
    from practice_answer a
    join t_question q on q.id = a.question_id
    where a.session_id = p_session
      and a.deleted_at is null;
end $$;

-- 7. 目标邮箱维度验证令牌冷却索引
CREATE INDEX IF NOT EXISTS idx_evt_lower_email_created
    ON public.email_verification_token USING btree (lower((email)::text), created_at DESC);

-- 7.1 清理冗余/未被业务使用的旧索引，并补齐高频查询安全索引（幂等、非唯一以兼容线上历史数据）
DROP INDEX IF EXISTS public.idx_q_cat_l1_ok;
DROP INDEX IF EXISTS public.idx_q_chapter_ok;
DROP INDEX IF EXISTS public.idx_wrong_review;
DROP INDEX IF EXISTS public.idx_session_user;
DROP INDEX IF EXISTS public.idx_kb_revision_search_trgm;

CREATE INDEX IF NOT EXISTS idx_chapter_parent
    ON public.t_chapter USING btree (parent_id) WHERE (NOT deleted);
CREATE INDEX IF NOT EXISTS idx_chapter_code
    ON public.t_chapter USING btree (code) WHERE (NOT deleted);
CREATE INDEX IF NOT EXISTS idx_epq_paper_q_active
    ON public.exam_paper_question USING btree (paper_id, question_id, item_order) WHERE is_active;
CREATE INDEX IF NOT EXISTS idx_sq_session_q
    ON public.session_question USING btree (session_id, question_id);
CREATE INDEX IF NOT EXISTS idx_practice_answer_user_q_active
    ON public.practice_answer USING btree (user_id, question_id) WHERE (deleted_at IS NULL);

-- 8. 维持最小权限收口（确保 PUBLIC 无执行权，仅对外部入口函数授予 quiz_app）
REVOKE ALL ON FUNCTION public._admin_apply_question_change(
    uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text
) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.finish_session(bigint, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.get_session_review(bigint) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.judge_answer(integer, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.submit_answer(bigint, integer, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.submit_feedback(integer, character varying, text, character varying) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
        REVOKE ALL ON FUNCTION public._admin_apply_question_change(
            uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text
        ) FROM quiz_app;
        GRANT EXECUTE ON FUNCTION public.finish_session(bigint, integer) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.get_session_review(bigint) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.judge_answer(integer, text) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.submit_answer(bigint, integer, text) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.submit_feedback(integer, character varying, text, character varying) TO quiz_app;
    END IF;
END $$;

COMMIT;
