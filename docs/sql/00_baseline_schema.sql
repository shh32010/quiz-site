-- ============================================================================
-- quiz-site 生产数据库纯净结构基线（Baseline Schema）
-- 导出基线日期：2026-11-27（PostgreSQL 17，管理后台受控快修/审计表与 P1/P2 全量迁移后，不含业务数据与临时备份表）
-- 用途：新环境空库初始化、灾备恢复对照及本地/CI 测试环境建库参考
-- ============================================================================

CREATE SCHEMA IF NOT EXISTS public;
CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;

CREATE SCHEMA IF NOT EXISTS auth;

CREATE OR REPLACE FUNCTION auth.uid() RETURNS uuid
    LANGUAGE sql STABLE
    AS $$
  select coalesce(
    nullif(current_setting('request.jwt.claim.sub', true), ''),
    (nullif(current_setting('request.jwt.claims', true), '')::jsonb ->> 'sub')
  )::uuid
$$;

--
-- PostgreSQL database dump
--


-- Dumped from database version 17.11 (Debian 17.11-0+deb13u1)
-- Dumped by pg_dump version 17.11 (Debian 17.11-0+deb13u1)

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET transaction_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Name: public; Type: SCHEMA; Schema: -; Owner: -
--

CREATE SCHEMA public;


--
-- Name: SCHEMA public; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON SCHEMA public IS 'standard public schema';


--
-- Name: _admin_apply_question_change(uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public._admin_apply_question_change(p_admin_id uuid, p_question_id integer, p_stem text, p_option_json text, p_correct text, p_analysis text, p_question_type smallint, p_blank_count smallint, p_score smallint, p_review_status text, p_qc_grade text, p_force_reset boolean, p_reason text, p_action text) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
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
         WHERE id = p_admin_id AND role = 'admin' AND NOT disabled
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
        SELECT coalesce(array_agg(DISTINCT session_id), '{}')
          INTO v_sessions
          FROM public.practice_answer
         WHERE question_id = p_question_id;

        DELETE FROM public.practice_answer WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_ans_cleared = ROW_COUNT;

        DELETE FROM public.wrong_question WHERE question_id = p_question_id;
        GET DIAGNOSTICS v_wrong_cleared = ROW_COUNT;

        IF cardinality(v_sessions) > 0 THEN
            UPDATE public.practice_session s
               SET score = sub.sc,
                   correct_count = sub.cc,
                   question_count = sub.cnt,
                   -- 与 PracticeService.finish 口径一致：总分按会话全部题目（含未答）计算，缺失时保留原值
                   total_score = coalesce(
                       (SELECT sum(q2.score)::integer
                          FROM public.session_question sq
                          JOIN public.t_question q2 ON q2.id = sq.question_id
                         WHERE sq.session_id = s.id),
                       s.total_score)
              FROM (
                   SELECT sid,
                          count(a.id)::integer AS cnt,
                          coalesce(sum(a.score_got), 0)::integer AS sc,
                          count(a.id) FILTER (WHERE a.is_correct)::integer AS cc,
                          coalesce(sum(q.score), 0)::integer AS tot
                     FROM unnest(v_sessions) AS sid
                     LEFT JOIN public.practice_answer a ON a.session_id = sid AND a.deleted_at IS NULL
                     LEFT JOIN public.t_question q ON q.id = a.question_id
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


--
-- Name: admin_rollback_question(uuid, bigint, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.admin_rollback_question(p_admin_id uuid, p_audit_id bigint, p_reason text DEFAULT ''::text) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
DECLARE
    v_target_id text;
    v_snap jsonb;
    v_note text;
BEGIN
    SELECT target_id, before_json
      INTO v_target_id, v_snap
      FROM public.admin_audit_log
     WHERE id = p_audit_id
       AND target_type = 'question'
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


--
-- Name: admin_update_question(uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.admin_update_question(p_admin_id uuid, p_question_id integer, p_stem text, p_option_json text, p_correct text, p_analysis text, p_question_type smallint, p_blank_count smallint, p_score smallint, p_review_status text, p_qc_grade text, p_force_reset boolean DEFAULT false, p_reason text DEFAULT ''::text) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
BEGIN
    RETURN public._admin_apply_question_change(
        p_admin_id, p_question_id, p_stem, p_option_json, p_correct, p_analysis,
        p_question_type, p_blank_count, p_score, p_review_status, p_qc_grade,
        p_force_reset, p_reason, 'question.update'
    );
END;
$$;


--
-- Name: ai_quota_refund(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.ai_quota_refund() RETURNS integer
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
     and day = (now() at time zone 'utc')::date
  returning cnt into v_cnt;
  return coalesce(v_cnt, 0);
end $$;


--
-- Name: ai_quota_take(integer); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.ai_quota_take(p_limit integer DEFAULT 50) RETURNS integer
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
  values (auth.uid(), (now() at time zone 'utc')::date, 1)
  on conflict (user_id, day) do update set cnt = ai_usage.cnt + 1
  returning cnt into v_cnt;
  if v_cnt > p_limit then
    raise exception '今日 AI 答疑次数已达上限（% 次/天）', p_limit;
  end if;
  return v_cnt;
end $$;


--
-- Name: finish_session(bigint, integer); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.finish_session(p_session bigint, p_total_score integer DEFAULT NULL::integer) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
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
end $$;


--
-- Name: get_answer(bigint, integer); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.get_answer(p_session bigint, p_question integer) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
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
end $$;


--
-- Name: get_question_html(integer); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.get_question_html(p_question integer) RETURNS text
    LANGUAGE plpgsql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
declare
  v_content text;
begin
  if auth.uid() is null then
    raise exception '未登录' using errcode = '28000';
  end if;
  select tc.content into v_content
  from t_question q
  join t_text_content tc on tc.id = q.info_text_content_id
  where q.id = p_question and not q.deleted;
  if v_content is null then
    return null;
  end if;
  begin
    return (v_content::jsonb) ->> 'titleContent';
  exception when others then
    return null;  -- 非 JSON 的内容包直接放弃（宁可无图不可乱渲染）
  end;
end $$;


--
-- Name: get_session_review(bigint); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.get_session_review(p_session bigint) RETURNS TABLE(question_id integer, correct text, analysis text)
    LANGUAGE plpgsql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
begin
  if auth.uid() is null then
    raise exception '未登录' using errcode = '28000';
  end if;
  if not exists (
    select 1 from practice_session s where s.id = p_session and s.user_id = auth.uid()
  ) then
    raise exception '会话无效';
  end if;
  return query
    select q.id, q.correct, q.analysis
    from practice_answer a
    join t_question q on q.id = a.question_id
    where a.session_id = p_session;
end $$;


--
-- Name: handle_feedback(bigint, character varying, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.handle_feedback(p_id bigint, p_status character varying, p_note text DEFAULT NULL::text) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
begin
  if not is_admin() then raise exception '无权限'; end if;
  if p_status not in ('handled', 'rejected', 'open') then raise exception '状态无效'; end if;
  update feedback set status = p_status, admin_note = left(p_note, 2000), handled_at = now()
   where id = p_id;
  return jsonb_build_object('ok', true);
end $$;


--
-- Name: handle_new_user(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.handle_new_user() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
begin
  insert into profiles (id, username, nickname)
  values (new.id,
          nullif(new.raw_user_meta_data ->> 'username', ''),
          coalesce(new.raw_user_meta_data ->> 'nickname',
                   new.raw_user_meta_data ->> 'username',
                   split_part(coalesce(new.email, ''), '@', 1)))
  on conflict (id) do nothing;
  return new;
end $$;


--
-- Name: is_admin(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.is_admin() RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$ select exists (select 1 from profiles where id = auth.uid() and role = 'admin') $$;


--
-- Name: judge_answer(integer, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.judge_answer(p_question integer, p_answer text) RETURNS jsonb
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


--
-- Name: norm_text(text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.norm_text(t text) RETURNS text
    LANGUAGE sql IMMUTABLE
    AS $$ select lower(regexp_replace(coalesce(t, ''), '[[:space:]　]+', '', 'g')) $$;


--
-- Name: pick_questions(integer, integer, text[], integer, integer, integer[]); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.pick_questions(p_subject integer, p_type integer, p_codes text[], p_count integer, p_difficult integer DEFAULT NULL::integer, p_exclude integer[] DEFAULT NULL::integer[]) RETURNS SETOF integer
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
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
    and (p_exclude is null or q.id <> all(p_exclude))
  order by random()
  limit greatest(p_count, 0);
$$;


--
-- Name: pick_questions_for_user(uuid, integer, integer, text[], integer, integer, integer[]); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.pick_questions_for_user(p_user uuid, p_subject integer, p_type integer, p_codes text[], p_count integer, p_difficult integer DEFAULT NULL::integer, p_exclude integer[] DEFAULT NULL::integer[]) RETURNS SETOF integer
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path TO 'public'
    AS $$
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
$$;


--
-- Name: propagate_kb_revision_search_text(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.propagate_kb_revision_search_text() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'public'
    AS $$
begin
  update public.kb_entry e
     set search_text = coalesce(new.search_text, '')
   where e.node_id = new.node_id
     and e.published_rev = new.rev_no;
  return new;
end $$;


--
-- Name: protect_gold_question(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.protect_gold_question() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'public'
    AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.is_golden THEN
            RAISE EXCEPTION 'gold question % cannot be deleted', OLD.id USING ERRCODE = '42501';
        END IF;
        RETURN OLD;
    END IF;

    IF OLD.is_golden THEN
        IF NEW.is_golden IS DISTINCT FROM OLD.is_golden
           OR NEW.stem IS DISTINCT FROM OLD.stem
           OR NEW.option_json IS DISTINCT FROM OLD.option_json
           OR NEW.correct IS DISTINCT FROM OLD.correct
           OR NEW.analysis IS DISTINCT FROM OLD.analysis
           OR NEW.question_type IS DISTINCT FROM OLD.question_type
           OR NEW.score IS DISTINCT FROM OLD.score
           OR NEW.blank_count IS DISTINCT FROM OLD.blank_count
           OR NEW.info_text_content_id IS DISTINCT FROM OLD.info_text_content_id
           OR NEW.has_image IS DISTINCT FROM OLD.has_image
           OR NEW.review_status IS DISTINCT FROM OLD.review_status
           OR NEW.deleted IS DISTINCT FROM OLD.deleted
        THEN
            RAISE EXCEPTION 'gold question % content is protected', OLD.id USING ERRCODE = '42501';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;


--
-- Name: revive_wrong_question(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.revive_wrong_question() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
begin
  if old.deleted_at is not null and new.last_wrong_at is distinct from old.last_wrong_at then
    new.deleted_at := null;
    new.wrong_count := 1;
  elsif new.last_wrong_at is distinct from old.last_wrong_at then
    new.deleted_at := null;
  end if;
  return new;
end $$;


--
-- Name: rls_auto_enable(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.rls_auto_enable() RETURNS event_trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'pg_catalog'
    AS $$
DECLARE
  cmd record;
  tbl name;
BEGIN
  FOR cmd IN
    SELECT *
    FROM pg_event_trigger_ddl_commands()
    WHERE command_tag IN ('CREATE TABLE', 'CREATE TABLE AS', 'SELECT INTO')
      AND object_type IN ('table','partitioned table')
  LOOP
     IF cmd.schema_name IS NOT NULL AND cmd.schema_name IN ('public') AND cmd.schema_name NOT IN ('pg_catalog','information_schema') AND cmd.schema_name NOT LIKE 'pg_toast%' AND cmd.schema_name NOT LIKE 'pg_temp%' THEN
      BEGIN
        SELECT c.relname INTO tbl FROM pg_catalog.pg_class c WHERE c.oid = cmd.objid;
        EXECUTE format('alter table if exists %I.%I enable row level security', cmd.schema_name, tbl);
        RAISE LOG 'rls_auto_enable: enabled RLS on %', cmd.object_identity;
      EXCEPTION
        WHEN OTHERS THEN
          RAISE LOG 'rls_auto_enable: failed to enable RLS on %', cmd.object_identity;
      END;
     ELSE
        RAISE LOG 'rls_auto_enable: skip % (either system schema or not in enforced list: %.)', cmd.object_identity, cmd.schema_name;
     END IF;
  END LOOP;
END;
$$;


--
-- Name: submit_answer(bigint, integer, text); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.submit_answer(p_session bigint, p_question integer, p_answer text) RETURNS jsonb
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
end $$;


--
-- Name: submit_feedback(integer, character varying, text, character varying); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.submit_feedback(p_question integer, p_type character varying, p_content text DEFAULT NULL::text, p_screenshot character varying DEFAULT NULL::character varying) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER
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
  if (select count(*) from feedback where user_id = v_user and created_at > now() - interval '24 hours') >= 20 then
    raise exception '今日反馈次数已达上限（20 条/天）';
  end if;
  insert into feedback (user_id, question_id, type, content, screenshot_url)
  values (v_user, p_question, p_type, left(p_content, 2000), left(p_screenshot, 512))
  returning id into v_id;
  return jsonb_build_object('ok', true, 'id', v_id);
end $$;


--
-- Name: sync_kb_entry_search_text(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.sync_kb_entry_search_text() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'public'
    AS $$
begin
  if new.published_rev is null then
    new.search_text := '';
  else
    select coalesce(r.search_text, '')
      into new.search_text
      from public.kb_revision r
     where r.node_id = new.node_id
       and r.rev_no = new.published_rev;
    new.search_text := coalesce(new.search_text, '');
  end if;
  return new;
end $$;


SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: admin_audit_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.admin_audit_log (
    id bigint NOT NULL,
    admin_id uuid NOT NULL,
    action character varying(48) NOT NULL,
    target_type character varying(32) NOT NULL,
    target_id character varying(64) NOT NULL,
    summary text NOT NULL,
    before_json jsonb,
    after_json jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: admin_audit_log_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.admin_audit_log_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: admin_audit_log_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.admin_audit_log_id_seq OWNED BY public.admin_audit_log.id;


--
-- Name: ai_explain_cache; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.ai_explain_cache (
    id bigint NOT NULL,
    question_id integer NOT NULL,
    mode character varying(16) NOT NULL,
    answer_md text NOT NULL,
    model character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ai_explain_cache_mode_check CHECK (((mode)::text = ANY (ARRAY[('explain'::character varying)::text, ('socratic'::character varying)::text, ('guide'::character varying)::text, ('guide_v2'::character varying)::text, ('variant'::character varying)::text])))
);


--
-- Name: ai_explain_cache_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.ai_explain_cache ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.ai_explain_cache_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: ai_usage; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.ai_usage (
    user_id uuid NOT NULL,
    day date NOT NULL,
    cnt integer DEFAULT 0 NOT NULL
);


--
-- Name: email_verification_token; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.email_verification_token (
    id bigint NOT NULL,
    profile_id uuid NOT NULL,
    token_hash text NOT NULL,
    email character varying(128) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    used_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: email_verification_token_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.email_verification_token ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.email_verification_token_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: exam_paper_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.exam_paper_question (
    paper_id integer NOT NULL,
    section_no smallint NOT NULL,
    section_name character varying(64),
    raw_section_name text,
    item_order smallint NOT NULL,
    question_id integer NOT NULL,
    is_active boolean DEFAULT true NOT NULL
);


--
-- Name: TABLE exam_paper_question; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.exam_paper_question IS '试卷题目物化表（由卷面框架 JSON 解析；is_active=题目当前是否活跃，用于过滤已下架题）';


--
-- Name: favorite_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.favorite_question (
    user_id uuid NOT NULL,
    question_id integer NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: feedback; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.feedback (
    id bigint NOT NULL,
    user_id uuid NOT NULL,
    question_id integer,
    type character varying(16) NOT NULL,
    content text,
    screenshot_url character varying(512),
    status character varying(16) DEFAULT 'open'::character varying NOT NULL,
    admin_note text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    handled_at timestamp with time zone,
    CONSTRAINT feedback_status_check CHECK (((status)::text = ANY (ARRAY[('open'::character varying)::text, ('handled'::character varying)::text, ('rejected'::character varying)::text]))),
    CONSTRAINT feedback_type_check CHECK (((type)::text = ANY (ARRAY[('answer'::character varying)::text, ('stem'::character varying)::text, ('option'::character varying)::text, ('image'::character varying)::text, ('other'::character varying)::text])))
);


--
-- Name: feedback_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.feedback ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.feedback_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: kb_asset; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.kb_asset (
    id bigint NOT NULL,
    sha256 character(64) NOT NULL,
    path text NOT NULL,
    w integer,
    h integer,
    kind character varying(20),
    license character varying(40) DEFAULT 'self-drawn'::character varying NOT NULL
);


--
-- Name: kb_asset_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.kb_asset_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: kb_asset_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.kb_asset_id_seq OWNED BY public.kb_asset.id;


--
-- Name: kb_entry; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.kb_entry (
    node_id integer NOT NULL,
    status character varying(20) DEFAULT 'draft'::character varying NOT NULL,
    published_rev integer,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    search_text text DEFAULT ''::text NOT NULL
);


--
-- Name: kb_revision; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.kb_revision (
    id bigint NOT NULL,
    node_id integer NOT NULL,
    rev_no integer NOT NULL,
    blocks jsonb DEFAULT '[]'::jsonb NOT NULL,
    html text DEFAULT ''::text NOT NULL,
    search_text text DEFAULT ''::text NOT NULL,
    source_ref jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: kb_revision_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.kb_revision_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: kb_revision_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.kb_revision_id_seq OWNED BY public.kb_revision.id;


--
-- Name: page_view; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.page_view (
    id bigint NOT NULL,
    path character varying(200) NOT NULL,
    visitor_id character varying(64) NOT NULL,
    referrer_host character varying(128),
    is_mobile boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: page_view_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.page_view ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.page_view_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: password_reset_request; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.password_reset_request (
    id bigint NOT NULL,
    username character varying(32) NOT NULL,
    contact character varying(128) NOT NULL,
    note text,
    status character varying(16) DEFAULT 'open'::character varying NOT NULL,
    admin_note text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    handled_at timestamp with time zone,
    CONSTRAINT password_reset_request_status_check CHECK (((status)::text = ANY ((ARRAY['open'::character varying, 'handled'::character varying, 'rejected'::character varying])::text[])))
);


--
-- Name: password_reset_request_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.password_reset_request ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.password_reset_request_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: password_reset_token; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.password_reset_token (
    id bigint NOT NULL,
    profile_id uuid NOT NULL,
    token_hash character(64) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    used_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: password_reset_token_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.password_reset_token ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.password_reset_token_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: practice_answer; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.practice_answer (
    id bigint NOT NULL,
    session_id bigint NOT NULL,
    user_id uuid NOT NULL,
    question_id integer NOT NULL,
    user_answer text,
    is_correct boolean,
    score_got smallint,
    duration_ms integer,
    answered_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone
);


--
-- Name: practice_answer_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.practice_answer ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.practice_answer_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: practice_session; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.practice_session (
    id bigint NOT NULL,
    user_id uuid NOT NULL,
    mode character varying(16) NOT NULL,
    target_id integer,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    score integer DEFAULT 0 NOT NULL,
    total_score integer DEFAULT 0 NOT NULL,
    correct_count integer DEFAULT 0 NOT NULL,
    question_count integer DEFAULT 0 NOT NULL,
    elapsed_sec integer,
    deleted_at timestamp with time zone,
    CONSTRAINT practice_session_mode_check CHECK (((mode)::text = ANY (ARRAY['chapter'::text, 'kp'::text, 'paper'::text, 'wrong'::text, 'random'::text, 'exam'::text, 'random_exam'::text, 'course'::text, 'single'::text, 'chapter_random'::text])))
);


--
-- Name: practice_session_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.practice_session ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.practice_session_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: profiles; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.profiles (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    nickname character varying(64),
    avatar_url character varying(512),
    role character varying(16) DEFAULT 'user'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    username character varying(32),
    password_hash text,
    email character varying(128),
    token_version integer DEFAULT 0 NOT NULL,
    last_ip character varying(64),
    last_login_at timestamp with time zone,
    email_verified boolean DEFAULT false NOT NULL,
    pending_email character varying(128),
    disabled boolean DEFAULT false NOT NULL,
    CONSTRAINT profiles_role_check CHECK (((role)::text = ANY ((ARRAY['user'::character varying, 'admin'::character varying, 'unlimited'::character varying])::text[])))
);


--
-- Name: session_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_question (
    session_id bigint NOT NULL,
    item_order smallint NOT NULL,
    question_id integer NOT NULL
);


--
-- Name: TABLE session_question; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.session_question IS '随机组卷题目清单（mode=random 的练习会话专用，按 item_order 出题）';


--
-- Name: site_announcement; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.site_announcement (
    id smallint DEFAULT 1 NOT NULL,
    version character varying(64) NOT NULL,
    title character varying(255) NOT NULL,
    subtitle text DEFAULT ''::text NOT NULL,
    date_label character varying(64) DEFAULT ''::character varying NOT NULL,
    footnote text DEFAULT ''::text NOT NULL,
    items_json jsonb DEFAULT '[]'::jsonb NOT NULL,
    history_json jsonb DEFAULT '[]'::jsonb NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: t_chapter; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_chapter (
    id integer NOT NULL,
    subject_id integer NOT NULL,
    parent_id integer,
    name character varying(255),
    level smallint DEFAULT 1,
    item_order integer,
    deleted boolean DEFAULT false NOT NULL,
    code character varying(16)
);


--
-- Name: TABLE t_chapter; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_chapter IS '章节表（单层，共 36 个：理论 17 / 实操 19）';


--
-- Name: COLUMN t_chapter.parent_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_chapter.parent_id IS 'DEPRECATED: 全空（单层章节体系），待迁移清理';


--
-- Name: t_exam_paper; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_exam_paper (
    id integer NOT NULL,
    name character varying(255),
    subject_id smallint,
    paper_type smallint,
    score integer,
    question_count smallint,
    suggest_time integer,
    frame_text_content_id integer,
    create_time timestamp with time zone,
    deleted boolean DEFAULT false NOT NULL
);


--
-- Name: t_knowledge_point; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_knowledge_point (
    id integer NOT NULL,
    subject_id integer,
    chapter_id integer,
    section character varying(64),
    title character varying(255),
    content text,
    importance character varying(16),
    item_order integer,
    deleted boolean DEFAULT false NOT NULL,
    course_name character varying(64),
    source character varying(255),
    confidence character varying(16),
    notes text,
    node_id integer
);


--
-- Name: TABLE t_knowledge_point; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_knowledge_point IS '知识点表：讲义/教材提炼的知识点正文与溯源（section 字段较脏，UI 勿用）';


--
-- Name: t_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_question (
    id integer NOT NULL,
    question_type smallint,
    subject_id smallint,
    score smallint,
    difficult smallint,
    correct text,
    info_text_content_id integer,
    create_time timestamp with time zone,
    deleted boolean DEFAULT false NOT NULL,
    chapter_id integer,
    stem text,
    option_json text,
    analysis text,
    source character varying(255),
    answer_source character varying(64),
    analysis_source character varying(64),
    confidence character varying(16),
    src_id character varying(64),
    quality_flags text[] DEFAULT '{}'::text[] NOT NULL,
    blank_count smallint,
    difficulty_labeled boolean DEFAULT false NOT NULL,
    audit_v smallint,
    cat_l1 text,
    cat_l2 text,
    cat_l3 text,
    cat_alt text[],
    qc_grade text,
    answer_check text,
    answer_ai text,
    audit_json jsonb,
    review_status text DEFAULT 'ok'::text NOT NULL,
    is_golden boolean DEFAULT false NOT NULL,
    has_image boolean DEFAULT false NOT NULL
);


--
-- Name: TABLE t_question; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_question IS '题目主表（54,215 行，含软删；correct 为答案，仅服务端可见）';


--
-- Name: COLUMN t_question.audit_v; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.audit_v IS '精读审计版本号（可重跑迭代对比）';


--
-- Name: COLUMN t_question.cat_l1; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.cat_l1 IS '审计:一级定位（理论 A/B；实操 S1-S6）';


--
-- Name: COLUMN t_question.cat_l2; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.cat_l2 IS '审计:二级定位（理论章 code 如 A2；实操节号如 3）';


--
-- Name: COLUMN t_question.cat_l3; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.cat_l3 IS '审计:最小标题编号（理论 x.y.z；实操 n.m）——对齐大纲树 JSON';


--
-- Name: COLUMN t_question.cat_alt; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.cat_alt IS '审计:次归属（一题跨两节时）';


--
-- Name: COLUMN t_question.qc_grade; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.qc_grade IS '审计:质量分级 good/warn/error';


--
-- Name: COLUMN t_question.answer_check; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.answer_check IS '审计:盲解与库内答案比对 match/mismatch/uncertain';


--
-- Name: COLUMN t_question.answer_ai; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.answer_ai IS '审计:盲解答案与推理（无解析题的解析草稿池）';


--
-- Name: COLUMN t_question.audit_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.t_question.audit_json IS '审计:LLM 原始结构化输出留档（精简版）';


--
-- Name: t_question_kp; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_question_kp (
    id integer NOT NULL,
    question_id integer NOT NULL,
    kp_id integer NOT NULL,
    match_source character varying(32),
    confidence character varying(16)
);


--
-- Name: t_subject; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_subject (
    id integer NOT NULL,
    name character varying(255),
    level integer,
    level_name character varying(255),
    item_order integer,
    deleted boolean DEFAULT false NOT NULL
);


--
-- Name: TABLE t_subject; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_subject IS '学科表：2=真题回放 4=理论题库 5=实操题库';


--
-- Name: t_text_content; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.t_text_content (
    id integer NOT NULL,
    content text,
    create_time timestamp with time zone
);


--
-- Name: TABLE t_text_content; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.t_text_content IS '内容包：渲染内容 JSON（题干 HTML 含图 base64、选项对象、试卷框架）';


--
-- Name: user_knowledge_progress; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.user_knowledge_progress (
    user_id uuid NOT NULL,
    section_id integer NOT NULL,
    progress_pct smallint DEFAULT 0 NOT NULL,
    learned boolean DEFAULT false NOT NULL,
    last_kp_id integer,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT user_knowledge_progress_progress_pct_check CHECK (((progress_pct >= 0) AND (progress_pct <= 100)))
);


--
-- Name: v_chapter_counts; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_chapter_counts AS
 SELECT chapter_id,
    (count(*))::integer AS cnt
   FROM public.t_question
  WHERE ((NOT deleted) AND (chapter_id IS NOT NULL) AND (review_status = 'ok'::text))
  GROUP BY chapter_id;


--
-- Name: v_course_counts; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_course_counts AS
 SELECT cat_l1 AS course,
    (count(*))::integer AS cnt
   FROM public.t_question
  WHERE ((NOT deleted) AND (review_status = 'ok'::text) AND (cat_l1 = ANY (ARRAY['A'::text, 'B'::text, 'S1'::text, 'S2'::text, 'S3'::text, 'S4'::text, 'S5'::text, 'S6'::text])))
  GROUP BY cat_l1;


--
-- Name: v_kp_counts; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_kp_counts AS
 SELECT chapter_id,
    (count(*))::integer AS cnt
   FROM public.t_knowledge_point
  WHERE ((NOT deleted) AND (chapter_id IS NOT NULL))
  GROUP BY chapter_id;


--
-- Name: v_kp_public; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_kp_public AS
 SELECT id,
    subject_id,
    chapter_id,
    title,
    content,
    importance,
    item_order
   FROM public.t_knowledge_point
  WHERE (NOT deleted);


--
-- Name: v_kp_question_ids; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_kp_question_ids AS
 SELECT k.question_id,
    k.kp_id
   FROM (public.t_question_kp k
     JOIN public.t_question q ON ((q.id = k.question_id)))
  WHERE (NOT q.deleted);


--
-- Name: v_question_public; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_question_public AS
 SELECT id,
    question_type,
    subject_id,
    chapter_id,
    score,
    stem,
    option_json,
    analysis,
    blank_count,
    quality_flags,
    has_image,
    review_status,
    cat_l1
   FROM public.t_question q
  WHERE (NOT deleted);


--
-- Name: VIEW v_question_public; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON VIEW public.v_question_public IS '题目公开视图：列白名单（不含 correct/治理字段），deleted 过滤，服务端读题唯一路径';


--
-- Name: wrong_question; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.wrong_question (
    id bigint NOT NULL,
    user_id uuid NOT NULL,
    question_id integer NOT NULL,
    wrong_count integer DEFAULT 1 NOT NULL,
    last_wrong_at timestamp with time zone DEFAULT now() NOT NULL,
    next_review_at timestamp with time zone DEFAULT (now() + '1 day'::interval) NOT NULL,
    streak_correct smallint DEFAULT 0 NOT NULL,
    resolved boolean DEFAULT false NOT NULL,
    deleted_at timestamp with time zone
);


--
-- Name: wrong_question_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

ALTER TABLE public.wrong_question ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME public.wrong_question_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);


--
-- Name: admin_audit_log id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.admin_audit_log ALTER COLUMN id SET DEFAULT nextval('public.admin_audit_log_id_seq'::regclass);


--
-- Name: kb_asset id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_asset ALTER COLUMN id SET DEFAULT nextval('public.kb_asset_id_seq'::regclass);


--
-- Name: kb_revision id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_revision ALTER COLUMN id SET DEFAULT nextval('public.kb_revision_id_seq'::regclass);


--
-- Name: admin_audit_log admin_audit_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.admin_audit_log
    ADD CONSTRAINT admin_audit_log_pkey PRIMARY KEY (id);


--
-- Name: ai_explain_cache ai_explain_cache_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.ai_explain_cache
    ADD CONSTRAINT ai_explain_cache_pkey PRIMARY KEY (id);


--
-- Name: ai_explain_cache ai_explain_cache_question_id_mode_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.ai_explain_cache
    ADD CONSTRAINT ai_explain_cache_question_id_mode_key UNIQUE (question_id, mode);


--
-- Name: ai_usage ai_usage_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.ai_usage
    ADD CONSTRAINT ai_usage_pkey PRIMARY KEY (user_id, day);


--
-- Name: email_verification_token email_verification_token_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.email_verification_token
    ADD CONSTRAINT email_verification_token_pkey PRIMARY KEY (id);


--
-- Name: exam_paper_question exam_paper_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.exam_paper_question
    ADD CONSTRAINT exam_paper_question_pkey PRIMARY KEY (paper_id, item_order);


--
-- Name: favorite_question favorite_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.favorite_question
    ADD CONSTRAINT favorite_question_pkey PRIMARY KEY (user_id, question_id);


--
-- Name: feedback feedback_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.feedback
    ADD CONSTRAINT feedback_pkey PRIMARY KEY (id);


--
-- Name: kb_asset kb_asset_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_asset
    ADD CONSTRAINT kb_asset_pkey PRIMARY KEY (id);


--
-- Name: kb_asset kb_asset_sha256_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_asset
    ADD CONSTRAINT kb_asset_sha256_key UNIQUE (sha256);


--
-- Name: kb_entry kb_entry_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_entry
    ADD CONSTRAINT kb_entry_pkey PRIMARY KEY (node_id);


--
-- Name: kb_revision kb_revision_node_id_rev_no_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_revision
    ADD CONSTRAINT kb_revision_node_id_rev_no_key UNIQUE (node_id, rev_no);


--
-- Name: kb_revision kb_revision_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_revision
    ADD CONSTRAINT kb_revision_pkey PRIMARY KEY (id);


--
-- Name: page_view page_view_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.page_view
    ADD CONSTRAINT page_view_pkey PRIMARY KEY (id);


--
-- Name: password_reset_request password_reset_request_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.password_reset_request
    ADD CONSTRAINT password_reset_request_pkey PRIMARY KEY (id);


--
-- Name: password_reset_token password_reset_token_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.password_reset_token
    ADD CONSTRAINT password_reset_token_pkey PRIMARY KEY (id);


--
-- Name: practice_answer practice_answer_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.practice_answer
    ADD CONSTRAINT practice_answer_pkey PRIMARY KEY (id);


--
-- Name: practice_answer practice_answer_session_id_question_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.practice_answer
    ADD CONSTRAINT practice_answer_session_id_question_id_key UNIQUE (session_id, question_id);


--
-- Name: practice_session practice_session_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.practice_session
    ADD CONSTRAINT practice_session_pkey PRIMARY KEY (id);


--
-- Name: profiles profiles_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.profiles
    ADD CONSTRAINT profiles_pkey PRIMARY KEY (id);


--
-- Name: session_question session_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_question
    ADD CONSTRAINT session_question_pkey PRIMARY KEY (session_id, item_order);


--
-- Name: site_announcement site_announcement_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.site_announcement
    ADD CONSTRAINT site_announcement_pkey PRIMARY KEY (id);


--
-- Name: t_chapter t_chapter_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_chapter
    ADD CONSTRAINT t_chapter_pkey PRIMARY KEY (id);


--
-- Name: t_exam_paper t_exam_paper_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_exam_paper
    ADD CONSTRAINT t_exam_paper_pkey PRIMARY KEY (id);


--
-- Name: t_knowledge_point t_knowledge_point_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_knowledge_point
    ADD CONSTRAINT t_knowledge_point_pkey PRIMARY KEY (id);


--
-- Name: t_question_kp t_question_kp_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_question_kp
    ADD CONSTRAINT t_question_kp_pkey PRIMARY KEY (id);


--
-- Name: t_question_kp t_question_kp_question_id_kp_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_question_kp
    ADD CONSTRAINT t_question_kp_question_id_kp_id_key UNIQUE (question_id, kp_id);


--
-- Name: t_question t_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_question
    ADD CONSTRAINT t_question_pkey PRIMARY KEY (id);


--
-- Name: t_subject t_subject_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_subject
    ADD CONSTRAINT t_subject_pkey PRIMARY KEY (id);


--
-- Name: t_text_content t_text_content_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.t_text_content
    ADD CONSTRAINT t_text_content_pkey PRIMARY KEY (id);


--
-- Name: user_knowledge_progress user_knowledge_progress_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_knowledge_progress
    ADD CONSTRAINT user_knowledge_progress_pkey PRIMARY KEY (user_id, section_id);


--
-- Name: wrong_question wrong_question_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.wrong_question
    ADD CONSTRAINT wrong_question_pkey PRIMARY KEY (id);


--
-- Name: wrong_question wrong_question_user_id_question_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.wrong_question
    ADD CONSTRAINT wrong_question_user_id_question_id_key UNIQUE (user_id, question_id);


--
-- Name: idx_admin_audit_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_admin_audit_created ON public.admin_audit_log USING btree (created_at DESC, id DESC);


--
-- Name: idx_admin_audit_target; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_admin_audit_target ON public.admin_audit_log USING btree (target_type, target_id, created_at DESC);


--
-- Name: idx_answer_user_q; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_answer_user_q ON public.practice_answer USING btree (user_id, question_id);


--
-- Name: idx_epq_q; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_epq_q ON public.exam_paper_question USING btree (question_id);


--
-- Name: idx_evt_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_evt_created_at ON public.email_verification_token USING btree (created_at);


--
-- Name: idx_evt_profile_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_evt_profile_created ON public.email_verification_token USING btree (profile_id, created_at DESC);


--
-- Name: idx_fav_question; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_fav_question ON public.favorite_question USING btree (question_id);


--
-- Name: idx_fav_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_fav_user ON public.favorite_question USING btree (user_id, created_at DESC);


--
-- Name: idx_feedback_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_feedback_status ON public.feedback USING btree (status, created_at DESC);


--
-- Name: idx_kb_entry_search_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_entry_search_trgm ON public.kb_entry USING gin (search_text public.gin_trgm_ops);


--
-- Name: idx_kb_revision_search_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kb_revision_search_trgm ON public.kb_revision USING gin (search_text public.gin_trgm_ops);


--
-- Name: idx_kp_chapter; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kp_chapter ON public.t_knowledge_point USING btree (chapter_id) WHERE (NOT deleted);


--
-- Name: idx_kp_node; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kp_node ON public.t_knowledge_point USING btree (node_id) WHERE (NOT deleted);


--
-- Name: idx_kp_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_kp_subject ON public.t_knowledge_point USING btree (subject_id) WHERE (NOT deleted);


--
-- Name: idx_pa_question; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pa_question ON public.practice_answer USING btree (question_id);


--
-- Name: idx_pa_user_answered_inc_q; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pa_user_answered_inc_q ON public.practice_answer USING btree (user_id, answered_at DESC) INCLUDE (question_id);


--
-- Name: idx_practice_answer_user_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_practice_answer_user_active ON public.practice_answer USING btree (user_id, answered_at DESC) WHERE (deleted_at IS NULL);


--
-- Name: idx_practice_session_user_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_practice_session_user_active ON public.practice_session USING btree (user_id, started_at DESC) WHERE (deleted_at IS NULL);


--
-- Name: idx_profiles_email_lower; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_profiles_email_lower ON public.profiles USING btree (lower((email)::text));


--
-- Name: idx_prr_status_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_prr_status_created ON public.password_reset_request USING btree (status, created_at DESC);


--
-- Name: idx_prt_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_prt_created_at ON public.password_reset_token USING btree (created_at);


--
-- Name: idx_prt_expires; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_prt_expires ON public.password_reset_token USING btree (expires_at) WHERE (used_at IS NULL);


--
-- Name: idx_prt_profile_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_prt_profile_created ON public.password_reset_token USING btree (profile_id, created_at DESC);


--
-- Name: idx_pv_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pv_created ON public.page_view USING btree (created_at);


--
-- Name: idx_pv_path_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pv_path_created ON public.page_view USING btree (path, created_at);


--
-- Name: idx_pv_visitor_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_pv_visitor_created ON public.page_view USING btree (visitor_id, created_at);


--
-- Name: idx_q_cat_l1_ok; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_cat_l1_ok ON public.t_question USING btree (cat_l1) WHERE ((NOT deleted) AND (review_status = 'ok'::text));


--
-- Name: idx_q_cat_l2_ok; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_cat_l2_ok ON public.t_question USING btree (cat_l2) WHERE ((NOT deleted) AND (review_status = 'ok'::text));


--
-- Name: idx_q_cat_l3_ok; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_cat_l3_ok ON public.t_question USING btree (cat_l3) WHERE ((NOT deleted) AND (review_status = 'ok'::text));


--
-- Name: idx_q_chapter; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_chapter ON public.t_question USING btree (chapter_id) WHERE (NOT deleted);


--
-- Name: idx_q_chapter_ok; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_chapter_ok ON public.t_question USING btree (chapter_id) WHERE ((NOT deleted) AND (review_status = 'ok'::text));


--
-- Name: idx_q_golden; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_golden ON public.t_question USING btree (id) WHERE (is_golden AND (NOT deleted));


--
-- Name: idx_q_quarantined; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_quarantined ON public.t_question USING btree (id) WHERE ((NOT deleted) AND (review_status = 'quarantined'::text));


--
-- Name: idx_q_src; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_src ON public.t_question USING btree (src_id);


--
-- Name: idx_q_stem_trgm; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_stem_trgm ON public.t_question USING gin (stem public.gin_trgm_ops) WHERE (NOT deleted);


--
-- Name: idx_q_subject_type; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_q_subject_type ON public.t_question USING btree (subject_id, question_type) WHERE (NOT deleted);


--
-- Name: idx_qkp_kp; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_qkp_kp ON public.t_question_kp USING btree (kp_id);


--
-- Name: idx_session_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_user ON public.practice_session USING btree (user_id, started_at DESC);


--
-- Name: idx_sq_question; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sq_question ON public.session_question USING btree (question_id);


--
-- Name: idx_ukp_user_updated; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_ukp_user_updated ON public.user_knowledge_progress USING btree (user_id, updated_at DESC);


--
-- Name: idx_wq_question; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_wq_question ON public.wrong_question USING btree (question_id);


--
-- Name: idx_wrong_review; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_wrong_review ON public.wrong_question USING btree (user_id, resolved, next_review_at);


--
-- Name: idx_wrong_review_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_wrong_review_active ON public.wrong_question USING btree (user_id, resolved, next_review_at, question_id) WHERE (deleted_at IS NULL);


--
-- Name: uq_profiles_username; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_profiles_username ON public.profiles USING btree (lower((username)::text));


--
-- Name: ux_evt_token_hash; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX ux_evt_token_hash ON public.email_verification_token USING btree (token_hash);


--
-- Name: ux_profiles_email_verified; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX ux_profiles_email_verified ON public.profiles USING btree (lower((email)::text)) WHERE ((email IS NOT NULL) AND email_verified);


--
-- Name: ux_prr_open_username; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX ux_prr_open_username ON public.password_reset_request USING btree (lower((username)::text)) WHERE ((status)::text = 'open'::text);


--
-- Name: ux_prt_token_hash; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX ux_prt_token_hash ON public.password_reset_token USING btree (token_hash);


--
-- Name: kb_entry trg_kb_entry_sync_search_text; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_kb_entry_sync_search_text BEFORE INSERT OR UPDATE OF node_id, published_rev, status ON public.kb_entry FOR EACH ROW EXECUTE FUNCTION public.sync_kb_entry_search_text();


--
-- Name: kb_revision trg_kb_revision_propagate_search_text; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_kb_revision_propagate_search_text AFTER INSERT OR UPDATE OF search_text ON public.kb_revision FOR EACH ROW EXECUTE FUNCTION public.propagate_kb_revision_search_text();


--
-- Name: t_question trg_protect_gold_question; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_protect_gold_question BEFORE DELETE OR UPDATE ON public.t_question FOR EACH ROW WHEN ((old.is_golden IS TRUE)) EXECUTE FUNCTION public.protect_gold_question();


--
-- Name: wrong_question trg_wrong_question_revive; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_wrong_question_revive BEFORE UPDATE ON public.wrong_question FOR EACH ROW EXECUTE FUNCTION public.revive_wrong_question();


--
-- Name: admin_audit_log admin_audit_log_admin_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.admin_audit_log
    ADD CONSTRAINT admin_audit_log_admin_id_fkey FOREIGN KEY (admin_id) REFERENCES public.profiles(id);


--
-- Name: email_verification_token email_verification_token_profile_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.email_verification_token
    ADD CONSTRAINT email_verification_token_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES public.profiles(id) ON DELETE CASCADE;


--
-- Name: kb_entry kb_entry_node_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_entry
    ADD CONSTRAINT kb_entry_node_id_fkey FOREIGN KEY (node_id) REFERENCES public.t_chapter(id) ON DELETE CASCADE;


--
-- Name: kb_entry kb_entry_published_rev_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_entry
    ADD CONSTRAINT kb_entry_published_rev_fkey FOREIGN KEY (node_id, published_rev) REFERENCES public.kb_revision(node_id, rev_no);


--
-- Name: kb_revision kb_revision_node_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.kb_revision
    ADD CONSTRAINT kb_revision_node_id_fkey FOREIGN KEY (node_id) REFERENCES public.t_chapter(id) ON DELETE CASCADE;


--
-- Name: password_reset_token password_reset_token_profile_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.password_reset_token
    ADD CONSTRAINT password_reset_token_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES public.profiles(id) ON DELETE CASCADE;


--
-- Name: practice_answer practice_answer_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.practice_answer
    ADD CONSTRAINT practice_answer_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.practice_session(id) ON DELETE CASCADE;


--
-- Name: session_question session_question_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_question
    ADD CONSTRAINT session_question_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.practice_session(id) ON DELETE CASCADE;


--
-- Name: user_knowledge_progress user_knowledge_progress_section_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_knowledge_progress
    ADD CONSTRAINT user_knowledge_progress_section_id_fkey FOREIGN KEY (section_id) REFERENCES public.t_chapter(id) ON DELETE CASCADE;


--
-- Name: user_knowledge_progress user_knowledge_progress_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_knowledge_progress
    ADD CONSTRAINT user_knowledge_progress_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.profiles(id) ON DELETE CASCADE;


--
-- Name: admin_audit_log; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.admin_audit_log ENABLE ROW LEVEL SECURITY;

--
-- Name: ai_explain_cache; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.ai_explain_cache ENABLE ROW LEVEL SECURITY;

--
-- Name: ai_usage; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.ai_usage ENABLE ROW LEVEL SECURITY;

--
-- Name: email_verification_token; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.email_verification_token ENABLE ROW LEVEL SECURITY;

--
-- Name: exam_paper_question; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.exam_paper_question ENABLE ROW LEVEL SECURITY;

--
-- Name: favorite_question; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.favorite_question ENABLE ROW LEVEL SECURITY;

--
-- Name: feedback fb_admin_all; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY fb_admin_all ON public.feedback TO authenticated USING (public.is_admin()) WITH CHECK (public.is_admin());


--
-- Name: feedback fb_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY fb_select_own ON public.feedback FOR SELECT TO authenticated USING ((auth.uid() = user_id));


--
-- Name: feedback; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.feedback ENABLE ROW LEVEL SECURITY;

--
-- Name: kb_asset; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.kb_asset ENABLE ROW LEVEL SECURITY;

--
-- Name: kb_entry; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.kb_entry ENABLE ROW LEVEL SECURITY;

--
-- Name: kb_revision; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.kb_revision ENABLE ROW LEVEL SECURITY;

--
-- Name: practice_answer pa_admin_all; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pa_admin_all ON public.practice_answer TO authenticated USING (public.is_admin()) WITH CHECK (public.is_admin());


--
-- Name: practice_answer pa_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pa_select_own ON public.practice_answer FOR SELECT TO authenticated USING ((auth.uid() = user_id));


--
-- Name: page_view; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.page_view ENABLE ROW LEVEL SECURITY;

--
-- Name: password_reset_request; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.password_reset_request ENABLE ROW LEVEL SECURITY;

--
-- Name: password_reset_token; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.password_reset_token ENABLE ROW LEVEL SECURITY;

--
-- Name: practice_answer; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.practice_answer ENABLE ROW LEVEL SECURITY;

--
-- Name: practice_session; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.practice_session ENABLE ROW LEVEL SECURITY;

--
-- Name: profiles; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.profiles ENABLE ROW LEVEL SECURITY;

--
-- Name: profiles profiles_admin_all; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY profiles_admin_all ON public.profiles TO authenticated USING (public.is_admin()) WITH CHECK (public.is_admin());


--
-- Name: profiles profiles_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY profiles_select_own ON public.profiles FOR SELECT TO authenticated USING ((auth.uid() = id));


--
-- Name: profiles profiles_update_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY profiles_update_own ON public.profiles FOR UPDATE TO authenticated USING ((auth.uid() = id)) WITH CHECK ((auth.uid() = id));


--
-- Name: practice_session ps_admin_all; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY ps_admin_all ON public.practice_session TO authenticated USING (public.is_admin()) WITH CHECK (public.is_admin());


--
-- Name: practice_session ps_insert_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY ps_insert_own ON public.practice_session FOR INSERT TO authenticated WITH CHECK ((auth.uid() = user_id));


--
-- Name: practice_session ps_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY ps_select_own ON public.practice_session FOR SELECT TO authenticated USING ((auth.uid() = user_id));


--
-- Name: practice_session ps_update_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY ps_update_own ON public.practice_session FOR UPDATE TO authenticated USING ((auth.uid() = user_id)) WITH CHECK ((auth.uid() = user_id));


--
-- Name: t_chapter pub_sel_chapter; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pub_sel_chapter ON public.t_chapter FOR SELECT TO anon, authenticated USING ((NOT deleted));


--
-- Name: exam_paper_question pub_sel_epq; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pub_sel_epq ON public.exam_paper_question FOR SELECT TO anon, authenticated USING (true);


--
-- Name: t_exam_paper pub_sel_paper; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pub_sel_paper ON public.t_exam_paper FOR SELECT TO anon, authenticated USING ((NOT deleted));


--
-- Name: t_subject pub_sel_subject; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY pub_sel_subject ON public.t_subject FOR SELECT TO anon, authenticated USING ((NOT deleted));


--
-- Name: session_question; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.session_question ENABLE ROW LEVEL SECURITY;

--
-- Name: session_question sq_insert_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY sq_insert_own ON public.session_question FOR INSERT TO authenticated WITH CHECK ((EXISTS ( SELECT 1
   FROM public.practice_session s
  WHERE ((s.id = session_question.session_id) AND (s.user_id = auth.uid())))));


--
-- Name: session_question sq_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY sq_select_own ON public.session_question FOR SELECT TO authenticated USING ((EXISTS ( SELECT 1
   FROM public.practice_session s
  WHERE ((s.id = session_question.session_id) AND (s.user_id = auth.uid())))));


--
-- Name: t_chapter; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_chapter ENABLE ROW LEVEL SECURITY;

--
-- Name: t_exam_paper; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_exam_paper ENABLE ROW LEVEL SECURITY;

--
-- Name: t_knowledge_point; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_knowledge_point ENABLE ROW LEVEL SECURITY;

--
-- Name: t_question; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_question ENABLE ROW LEVEL SECURITY;

--
-- Name: t_question_kp; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_question_kp ENABLE ROW LEVEL SECURITY;

--
-- Name: t_subject; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_subject ENABLE ROW LEVEL SECURITY;

--
-- Name: t_text_content; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.t_text_content ENABLE ROW LEVEL SECURITY;

--
-- Name: user_knowledge_progress; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.user_knowledge_progress ENABLE ROW LEVEL SECURITY;

--
-- Name: wrong_question wq_select_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY wq_select_own ON public.wrong_question FOR SELECT TO authenticated USING ((auth.uid() = user_id));


--
-- Name: wrong_question wq_update_own; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY wq_update_own ON public.wrong_question FOR UPDATE TO authenticated USING ((auth.uid() = user_id)) WITH CHECK ((auth.uid() = user_id));


--
-- Name: wrong_question; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.wrong_question ENABLE ROW LEVEL SECURITY;

--
-- PostgreSQL database dump complete
--

-- 最小权限补充：ai_quota_refund 与后台受控快修/审计对象仅允许应用角色最小权限调用
DO $$
BEGIN
  REVOKE ALL ON FUNCTION public.ai_quota_refund() FROM PUBLIC;
  REVOKE ALL ON TABLE public.admin_audit_log FROM PUBLIC;
  REVOKE ALL ON FUNCTION public._admin_apply_question_change(uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text) FROM PUBLIC;
  REVOKE ALL ON FUNCTION public.admin_update_question(uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text) FROM PUBLIC;
  REVOKE ALL ON FUNCTION public.admin_rollback_question(uuid, bigint, text) FROM PUBLIC;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
    GRANT EXECUTE ON FUNCTION public.ai_quota_refund() TO quiz_app;
    GRANT SELECT, INSERT ON TABLE public.admin_audit_log TO quiz_app;
    GRANT USAGE, SELECT ON SEQUENCE public.admin_audit_log_id_seq TO quiz_app;
    GRANT EXECUTE ON FUNCTION public.admin_update_question(uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text) TO quiz_app;
    GRANT EXECUTE ON FUNCTION public.admin_rollback_question(uuid, bigint, text) TO quiz_app;
  END IF;
END $$;
