-- ============================================================================
-- 首轮代码深度审查加固迁移（2026-12-10）
-- 1. _admin_apply_question_change：
--    - 拦截多空填空题误用换行代替中文分号「；」；
--    - 判分字段变更重算已完结会话时，同步移除已完结会话 session_question 中的受影响题位，
--      并按剩余有效题重算 question_count / total_score，保证报告与历史页口径一致；
-- 2. admin_rollback_question：前置管理员权限/未停用校验，且仅允许回滚题目更新/回滚审计记录；
-- 3. ai_quota_take / ai_quota_refund：统一切换为 Asia/Shanghai 自然日，对齐后台统计口径；
-- 4. is_admin：补充 not coalesce(disabled, false) 封禁态拦截；
-- 5. judge_answer / submit_answer：多选题字母去重（防止 AA 等重复选项触发误判或半对），submit_answer 补充 review_status = 'ok'；
-- 6. 补充 practice_answer 活跃作答时间索引与 feedback(question_id, status) 索引；
-- 7. 收口本次涉及全部 SECURITY DEFINER 函数的 PUBLIC 执行权并附无污染子事务自检断言。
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
    -- 多空填空题数据库按中文分号「；」拆空，禁止管理员误用纯换行保存导致判分失效
    IF p_question_type = 4 AND coalesce(p_blank_count, 0) > 1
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
        -- 收集所有受影响的会话（包括作答过该题的会话以及包含该题的已完结会话）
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

        DELETE FROM public.practice_answer WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_ans_cleared = ROW_COUNT;

        DELETE FROM public.wrong_question WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_wrong_cleared = ROW_COUNT;

        -- 仅从已完结会话的 session_question 移除该题（未完结会话保留题位供考生继续作答）
        DELETE FROM public.session_question sq
         USING public.practice_session s
         WHERE sq.session_id = s.id
           AND sq.question_id = p_question_id
           AND s.finished_at IS NOT NULL;

        IF cardinality(v_sessions) > 0 THEN
            UPDATE public.practice_session s
               SET score = sub.sc,
                   correct_count = sub.cc,
                   question_count = coalesce(
                       (SELECT count(*)::integer
                          FROM public.session_question sq
                         WHERE sq.session_id = s.id),
                       0),
                   total_score = coalesce(
                       (SELECT sum(q2.score)::integer
                          FROM public.session_question sq
                          JOIN public.t_question q2 ON q2.id = sq.question_id
                         WHERE sq.session_id = s.id),
                       0)
              FROM (
                   SELECT sid,
                          coalesce(sum(a.score_got), 0)::integer AS sc,
                          count(a.id) FILTER (WHERE a.is_correct)::integer AS cc
                     FROM unnest(v_sessions) AS sid
                     LEFT JOIN public.practice_answer a ON a.session_id = sid AND a.deleted_at IS NULL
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

-- 2. 回滚函数：前置管理员权限校验，并严格限制可回滚动作类型
CREATE OR REPLACE FUNCTION public.admin_rollback_question(
    p_admin_id uuid,
    p_audit_id bigint,
    p_reason text DEFAULT ''
) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path TO 'public'
AS $$
DECLARE
    v_target_id text;
    v_snap jsonb;
    v_note text;
BEGIN
    IF p_admin_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.profiles
         WHERE id = p_admin_id AND role = 'admin' AND NOT coalesce(disabled, false)
    ) THEN
        RAISE EXCEPTION '无有效管理员权限' USING ERRCODE = '42501';
    END IF;

    SELECT target_id, before_json
      INTO v_target_id, v_snap
      FROM public.admin_audit_log
     WHERE id = p_audit_id
       AND target_type = 'question'
       AND action IN ('question.update', 'question.rollback')
       AND before_json IS NOT NULL;

    IF NOT FOUND THEN
        RAISE EXCEPTION '未找到可回滚的题目审计快照' USING ERRCODE = 'P0001';
    END IF;

    v_note := format('恢复至审计 #%s 修改前版本%s',
                     p_audit_id,
                     CASE WHEN btrim(coalesce(p_reason, '')) <> '' THEN '（' || btrim(p_reason) || '）' ELSE '' END);

    RETURN public._admin_apply_question_change(
        p_admin_id,
        v_target_id::integer,
        v_snap ->> 'stem',
        v_snap ->> 'optionJson',
        v_snap ->> 'correct',
        v_snap ->> 'analysis',
        (v_snap ->> 'questionType')::smallint,
        CASE WHEN v_snap -> 'blankCount' IS NULL OR jsonb_typeof(v_snap -> 'blankCount') = 'null'
             THEN NULL ELSE (v_snap ->> 'blankCount')::smallint END,
        (v_snap ->> 'score')::smallint,
        coalesce(v_snap ->> 'reviewStatus', 'ok'),
        v_snap ->> 'qcGrade',
        false,
        v_note,
        'question.rollback'
    );
END;
$$;

-- 3. AI 每日生成配额统一对齐 Asia/Shanghai 自然日（与管理后台今日统计及阅读防爬上限一致）
CREATE OR REPLACE FUNCTION public.ai_quota_take(p_limit integer DEFAULT 50) RETURNS integer
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
declare
  v_cnt integer;
begin
  if auth.uid() is null then
    raise exception '未登录' using errcode = '28000';
  end if;
  insert into ai_usage (user_id, day, cnt)
  values (auth.uid(), (now() at time zone 'Asia/Shanghai')::date, 1)
  on conflict (user_id, day) do update set cnt = ai_usage.cnt + 1
  returning cnt into v_cnt;
  if v_cnt > p_limit then
    raise exception '今日 AI 答疑次数已达上限（% 次/天）', p_limit;
  end if;
  return v_cnt;
end $$;

CREATE OR REPLACE FUNCTION public.ai_quota_refund() RETURNS integer
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
declare
  v_cnt integer;
begin
  if auth.uid() is null then
    raise exception '未登录' using errcode = '28000';
  end if;
  update ai_usage
     set cnt = greatest(ai_usage.cnt - 1, 0)
   where user_id = auth.uid()
     and day = (now() at time zone 'Asia/Shanghai')::date
  returning cnt into v_cnt;
  return coalesce(v_cnt, 0);
end $$;

-- 4. is_admin() 补充封禁状态拦截
CREATE OR REPLACE FUNCTION public.is_admin() RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$ select exists (select 1 from profiles where id = auth.uid() and role = 'admin' and not coalesce(disabled, false)) $$;

-- 5. judge_answer / submit_answer 多选题字母去重，submit_answer 同步拦截非 ok 状态题
CREATE OR REPLACE FUNCTION public.judge_answer(p_question integer, p_answer text) RETURNS jsonb
    LANGUAGE plpgsql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
declare
  q t_question%rowtype;
  v_ans text := upper(regexp_replace(coalesce(p_answer, ''), '[^A-Za-z]', '', 'g'));
  v_cor text;
  v_full boolean := false;
  got numeric := 0;
begin
  select * into q from t_question where id = p_question and not deleted and review_status = 'ok';
  if not found then
    raise exception '题目不存在或已下架';
  end if;

  v_cor := upper(regexp_replace(coalesce(q.correct, ''), '[^A-Za-z]', '', 'g'));

  if q.question_type in (1, 3) then
    v_full := (v_ans <> '' and v_ans = v_cor);
    got := case when v_full then q.score else 0 end;
  elsif q.question_type = 2 then
    declare
      ans_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_ans, null)) c);
      cor_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_cor, null)) c);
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
      -- 用户按行输入时也视作分空（仅在分号分出的数量对不上时启用）
      if coalesce(array_length(ans_parts, 1), 1) <> n then
        ans_parts := regexp_split_to_array(coalesce(p_answer, ''), '[；\r\n]+');
      end if;
      if coalesce(array_length(ans_parts, 1), 1) = n then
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
      got := round(greatest(q.score, 0)::numeric * m / n);
      v_full := (m = n and m > 0);
    end;
  end if;

  return jsonb_build_object(
    'is_correct', v_full, 'score_got', got, 'max_score', q.score,
    'correct', replace(q.correct, '¦', ' 或 '), 'analysis', q.analysis);
end $$;

CREATE OR REPLACE FUNCTION public.submit_answer(p_session bigint, p_question integer, p_answer text) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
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

  select * into q from t_question where id = p_question and not deleted and review_status = 'ok';
  if not found then raise exception '题目不存在或已下架'; end if;

  v_cor := upper(regexp_replace(coalesce(q.correct, ''), '[^A-Za-z]', '', 'g'));

  if q.question_type in (1, 3) then
    v_full := (v_ans <> '' and v_ans = v_cor);
    got := case when v_full then q.score else 0 end;
  elsif q.question_type = 2 then
    declare
      ans_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_ans, null)) c);
      cor_arr text[] := (select coalesce(array_agg(distinct c order by c), '{}') from unnest(string_to_array(v_cor, null)) c);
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
end $$;

-- 6. 补充高频统计/巡检/反馈关联子查询索引
CREATE INDEX IF NOT EXISTS idx_practice_answer_answered_active
    ON public.practice_answer (answered_at DESC)
    WHERE (deleted_at IS NULL);

CREATE INDEX IF NOT EXISTS idx_feedback_question_status
    ON public.feedback (question_id, status)
    WHERE (question_id IS NOT NULL);

-- 7. 收口本次涉及全部 SECURITY DEFINER 函数的 PUBLIC 执行权并按最小权限授权 quiz_app
REVOKE ALL ON FUNCTION public._admin_apply_question_change(
    uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text
) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.admin_rollback_question(uuid, bigint, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.ai_quota_take(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.ai_quota_refund() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.is_admin() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.judge_answer(integer, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.submit_answer(bigint, integer, text) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
        GRANT EXECUTE ON FUNCTION public.admin_rollback_question(uuid, bigint, text) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.ai_quota_take(integer) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.ai_quota_refund() TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.is_admin() TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.judge_answer(integer, text) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.submit_answer(bigint, integer, text) TO quiz_app;
    END IF;
END $$;

-- 8. 无污染子事务自检断言（验证完成后通过 P9999 回滚全部临时测试数据）
DO $$
BEGIN
    BEGIN
        DECLARE
            v_admin uuid;
            v_fill public.t_question%ROWTYPE;
            v_multi public.t_question%ROWTYPE;
            v_blocked boolean := false;
            v_res jsonb;
        BEGIN
            INSERT INTO public.profiles (username, role, password_hash)
            VALUES ('__selftest_admin_20261210__', 'admin', 'x')
            RETURNING id INTO v_admin;

            -- 断言 1：多空填空题误用纯换行保存必须被 P0001 拦截
            SELECT * INTO v_fill FROM public.t_question
             WHERE NOT is_golden AND NOT deleted AND question_type = 4 LIMIT 1;
            IF v_fill.id IS NOT NULL THEN
                BEGIN
                    PERFORM public.admin_update_question(
                        v_admin, v_fill.id, v_fill.stem, v_fill.option_json,
                        E'空1\n空2', v_fill.analysis, 4::smallint, 2::smallint,
                        coalesce(v_fill.score, 2::smallint), 'ok', v_fill.qc_grade, false, '自检多空换行拦截'
                    );
                EXCEPTION WHEN raise_exception THEN
                    v_blocked := true;
                END;
                IF NOT v_blocked THEN
                    RAISE EXCEPTION '多空填空题误用换行未被拦截';
                END IF;
            END IF;

            -- 断言 2：多选题传入重复字母（如 AA）去重后判分正确（若正确答案含至少 2 个不同字母，答 AA 仅含首字母按子集给半分而非判全对）
            SELECT * INTO v_multi FROM public.t_question
             WHERE NOT deleted AND review_status = 'ok' AND question_type = 2
               AND length(upper(regexp_replace(coalesce(correct, ''), '[^A-Za-z]', '', 'g'))) >= 2
               AND left(upper(regexp_replace(coalesce(correct, ''), '[^A-Za-z]', '', 'g')), 1)
                   <> substr(upper(regexp_replace(coalesce(correct, ''), '[^A-Za-z]', '', 'g')), 2, 1)
             LIMIT 1;
            IF v_multi.id IS NOT NULL THEN
                v_res := public.judge_answer(
                    v_multi.id,
                    repeat(left(upper(regexp_replace(v_multi.correct, '[^A-Za-z]', '', 'g')), 1), 2)
                );
                IF coalesce((v_res ->> 'is_correct')::boolean, true) IS TRUE THEN
                    RAISE EXCEPTION '多选题重复字母判分异常';
                END IF;
            END IF;

            -- 断言 3：admin_rollback_question 前置权限校验必须拒绝空或非管理员
            v_blocked := false;
            BEGIN
                PERFORM public.admin_rollback_question(NULL, 1, '自检越权');
            EXCEPTION WHEN insufficient_privilege THEN
                v_blocked := true;
            END;
            IF NOT v_blocked THEN
                RAISE EXCEPTION 'admin_rollback_question 未拦截空管理员 ID';
            END IF;

            RAISE EXCEPTION '__selftest_clean_rollback__' USING ERRCODE = 'P9999';
        END;
    EXCEPTION WHEN SQLSTATE 'P9999' THEN
        NULL;
    END;
END $$;

COMMIT;
