-- ============================================================================
-- 管理后台全功能升级数据库迁移（2026-11-26）
-- 1. profiles 表新增 disabled 账号停用标记列；
-- 2. 新建只追加后台审计日志表 public.admin_audit_log（quiz_app 仅授予 SELECT, INSERT）；
-- 3. 新建受控 SECURITY DEFINER 函数 admin_update_question / admin_rollback_question：
--    - 保持 quiz_app 对 t_question 只读防线不变；
--    - 函数内二次校验调用者为有效 admin 且目标非金标题（is_golden = false）；
--    - 智能判定判分字段变更，按需清理该题作答与错题并重算已完结会话得分，始终清理该题 AI 缓存；
--    - 自动写入修改前后完整 JSON 快照支持一键回滚；
-- 4. 内置子事务无污染自检断言，任一校验不符整笔迁移自动回滚。
-- ============================================================================

BEGIN;

-- 1. 账号封禁状态列
ALTER TABLE public.profiles
    ADD COLUMN IF NOT EXISTS disabled boolean DEFAULT false NOT NULL;

-- 2. 统一后台操作审计表（应用账号仅允许 INSERT 与 SELECT，禁止篡改或删除审计历史）
CREATE TABLE IF NOT EXISTS public.admin_audit_log (
    id bigserial PRIMARY KEY,
    admin_id uuid NOT NULL REFERENCES public.profiles(id),
    action character varying(48) NOT NULL,
    target_type character varying(32) NOT NULL,
    target_id character varying(64) NOT NULL,
    summary text NOT NULL,
    before_json jsonb,
    after_json jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_admin_audit_created
    ON public.admin_audit_log (created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_admin_audit_target
    ON public.admin_audit_log (target_type, target_id, created_at DESC);

REVOKE ALL ON TABLE public.admin_audit_log FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
        GRANT SELECT, INSERT ON TABLE public.admin_audit_log TO quiz_app;
        GRANT USAGE, SELECT ON SEQUENCE public.admin_audit_log_id_seq TO quiz_app;
    END IF;
END $$;

-- 3. 内部核心执行函数（供快修与回滚共用，不直接开放给 PUBLIC）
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

REVOKE ALL ON FUNCTION public._admin_apply_question_change(
    uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text, text
) FROM PUBLIC;

-- 4. 对外开放给应用层的受控快修与一键回滚入口
CREATE OR REPLACE FUNCTION public.admin_update_question(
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
    p_force_reset boolean DEFAULT false,
    p_reason text DEFAULT ''
) RETURNS jsonb
    LANGUAGE plpgsql
    SECURITY DEFINER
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

REVOKE ALL ON FUNCTION public.admin_update_question(
    uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text
) FROM PUBLIC;

REVOKE ALL ON FUNCTION public.admin_rollback_question(uuid, bigint, text) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
        GRANT EXECUTE ON FUNCTION public.admin_update_question(
            uuid, integer, text, text, text, text, smallint, smallint, smallint, text, text, boolean, text
        ) TO quiz_app;
        GRANT EXECUTE ON FUNCTION public.admin_rollback_question(uuid, bigint, text) TO quiz_app;
    END IF;
END $$;

-- 5. 无污染子事务自检断言（验证完成后通过 P9999 回滚全部临时测试数据）
DO $$
BEGIN
    BEGIN
        DECLARE
            v_admin uuid;
            v_gold public.t_question%ROWTYPE;
            v_norm public.t_question%ROWTYPE;
            v_choice public.t_question%ROWTYPE;
            v_res jsonb;
            v_rb jsonb;
            v_blocked boolean := false;
        BEGIN
            INSERT INTO public.profiles (username, role, password_hash)
            VALUES ('__selftest_admin_20261126__', 'admin', 'x')
            RETURNING id INTO v_admin;

            SELECT * INTO v_gold FROM public.t_question WHERE is_golden IS TRUE AND NOT deleted LIMIT 1;
            SELECT * INTO v_norm FROM public.t_question WHERE NOT is_golden AND NOT deleted AND review_status = 'ok' LIMIT 1;
            SELECT * INTO v_choice FROM public.t_question
             WHERE NOT is_golden AND NOT deleted AND question_type IN (1, 2) AND option_json IS NOT NULL
               AND left(btrim(option_json), 1) = '{'
             LIMIT 1;

            -- 断言 3：选项 JSON 仅格式不同（jsonb 规范化后键序/空白变化）不得触发 judgeChanged
            IF v_choice.id IS NOT NULL THEN
                v_res := public.admin_update_question(
                    v_admin, v_choice.id, v_choice.stem, (v_choice.option_json::jsonb)::text, v_choice.correct || ' ',
                    v_choice.analysis, v_choice.question_type, v_choice.blank_count, v_choice.score,
                    v_choice.review_status, v_choice.qc_grade, false, '自检选项格式化'
                );
                IF (v_res ->> 'judgeChanged')::boolean IS NOT FALSE THEN
                    RAISE EXCEPTION '选项 JSON 仅格式变化时误触发了 judgeChanged';
                END IF;
            END IF;

            -- 断言 1：金标题在线快修必须被 42501 拒绝
            IF v_gold.id IS NOT NULL THEN
                BEGIN
                    PERFORM public.admin_update_question(
                        v_admin, v_gold.id, v_gold.stem, v_gold.option_json, v_gold.correct,
                        coalesce(v_gold.analysis, '') || 'test', v_gold.question_type,
                        v_gold.blank_count, v_gold.score, v_gold.review_status, v_gold.qc_grade,
                        false, '自检金标拦截'
                    );
                EXCEPTION WHEN insufficient_privilege THEN
                    v_blocked := true;
                END;
                IF NOT v_blocked THEN
                    RAISE EXCEPTION '金标题在线修改未被拦截';
                END IF;
            END IF;

            -- 断言 2：非金标题仅润色解析时 judgeChanged 应为 false，且支持一键回滚恢复原值
            IF v_norm.id IS NOT NULL THEN
                v_res := public.admin_update_question(
                    v_admin, v_norm.id, v_norm.stem, v_norm.option_json, v_norm.correct,
                    coalesce(v_norm.analysis, '') || '【自检润色】', v_norm.question_type,
                    v_norm.blank_count, v_norm.score, v_norm.review_status, v_norm.qc_grade,
                    false, '自检解析微调'
                );
                IF (v_res ->> 'judgeChanged')::boolean IS NOT FALSE THEN
                    RAISE EXCEPTION '仅修改解析时误触发了 judgeChanged';
                END IF;

                v_rb := public.admin_rollback_question(v_admin, (v_res ->> 'auditId')::bigint, '自检回滚');
                IF coalesce((SELECT analysis FROM public.t_question WHERE id = v_norm.id), '')
                   IS DISTINCT FROM coalesce(v_norm.analysis, '') THEN
                    RAISE EXCEPTION '一键回滚未能精确恢复原解析';
                END IF;
            END IF;

            -- 主动触发自定义异常回滚子事务内的全部测试写入
            RAISE EXCEPTION '__selftest_clean_rollback__' USING ERRCODE = 'P9999';
        END;
    EXCEPTION WHEN SQLSTATE 'P9999' THEN
        NULL;
    END;
END $$;

COMMIT;
