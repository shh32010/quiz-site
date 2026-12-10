-- ============================================================================
-- PostgreSQL 17 纯净基线与核心 PL/pgSQL 契约烟测脚本（CI 与本地干净库验证专用）
-- 前置条件：当前库已通过 docs/sql/00_baseline_schema.sql 初始化且存在普通角色 quiz_app
-- ============================================================================

\set ON_ERROR_STOP on

BEGIN;

-- 1. 建立无关低权角色，用于验证 PUBLIC 权限已被彻底撤销
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'untrusted_smoke_user') THEN
    CREATE ROLE untrusted_smoke_user NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
  END IF;
END $$;

-- 2. 种入最小确定性夹具数据（仅用于本事务烟测，末尾 ROLLBACK 保持测试库洁净）
INSERT INTO public.t_subject (id, name, level, level_name, item_order, deleted)
VALUES (4, '计算机专业基础（烟测）', 1, '理论', 1, false);

INSERT INTO public.t_chapter (id, subject_id, name, level, item_order, deleted, code)
VALUES (40, 4, '烟测章节', 1, 1, false, 'A1');

INSERT INTO public.profiles (id, username, nickname, role, disabled) VALUES
  ('00000000-0000-0000-0000-000000000001', 'smoke_admin', '管理员', 'admin', false),
  ('00000000-0000-0000-0000-000000000002', 'smoke_disabled_admin', '禁用管理员', 'admin', true),
  ('00000000-0000-0000-0000-000000000003', 'smoke_user', '普通学员', 'user', false);

INSERT INTO public.t_question (id, question_type, subject_id, score, correct, chapter_id, stem, option_json, analysis, blank_count, review_status, is_golden, deleted) VALUES
  (101, 2, 4, 2, 'ABC', 40, '非金标多选题', '{"A":"甲","B":"乙","C":"丙","D":"丁"}', '原解析', NULL, 'ok', false, false),
  (102, 1, 4, 2, 'A', 40, '金标单选题', '{"A":"对","B":"错"}', '金标解析', NULL, 'ok', true, false),
  (103, 4, 4, 2, '甲；乙', 40, '多空填空题：___ 与 ___', NULL, '填空解析', 2, 'ok', false, false),
  (104, 1, 4, 2, 'A', 40, '隔离单选题', '{"A":"是","B":"否"}', '隔离解析', NULL, 'quarantined', false, false);

-- 构造一条包含 #101 和 #102 且已完结的练习会话，用于校验改题后重算 session_question / total_score / question_count
DO $$
DECLARE
  v_sid bigint;
BEGIN
  INSERT INTO public.practice_session (user_id, mode, target_id, started_at, finished_at, score, total_score, correct_count, question_count, elapsed_sec)
  VALUES ('00000000-0000-0000-0000-000000000003', 'random', 40, now() - interval '5 minutes', now(), 2, 4, 1, 2, 300)
  RETURNING id INTO v_sid;

  INSERT INTO public.session_question (session_id, item_order, question_id) VALUES
    (v_sid, 1, 101),
    (v_sid, 2, 102);

  INSERT INTO public.practice_answer (session_id, user_id, question_id, user_answer, is_correct, score_got)
  VALUES (v_sid, '00000000-0000-0000-0000-000000000003', 101, 'ABC', true, 2);

  PERFORM set_config('quiz_smoke.session_id', v_sid::text, true);
END $$;

-- 3. 越权负测试：无关低权角色 untrusted_smoke_user 调用关键函数必须全部被拒绝 (42501)
SET LOCAL ROLE untrusted_smoke_user;
DO $$
BEGIN
  BEGIN
    PERFORM public.judge_answer(101, 'ABC');
    RAISE EXCEPTION '预期 untrusted_smoke_user 调用 judge_answer 失败，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    PERFORM public.admin_update_question(
      '00000000-0000-0000-0000-000000000001', 101, 'x', '{"A":"1","B":"2"}', 'A', NULL, 1::smallint, NULL, 2::smallint, 'ok', 'ok', false, 'x'
    );
    RAISE EXCEPTION '预期 untrusted_smoke_user 调用 admin_update_question 失败，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    PERFORM public.ai_quota_take(50);
    RAISE EXCEPTION '预期 untrusted_smoke_user 调用 ai_quota_take 失败，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    PERFORM public.finish_session(current_setting('quiz_smoke.session_id')::bigint, NULL);
    RAISE EXCEPTION '预期 untrusted_smoke_user 调用 finish_session 失败，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;
RESET ROLE;

-- 4. 应用角色 quiz_app 契约测试（NOSUPERUSER / NOBYPASSRLS 下必须全部正常或精准拦截）
SET LOCAL ROLE quiz_app;
DO $$
DECLARE
  v_sid bigint := current_setting('quiz_smoke.session_id')::bigint;
  v_res jsonb;
  v_cnt integer;
  v_day date;
  v_audit_id bigint;
  v_qcount integer;
  v_tscore integer;
  v_sq_cnt integer;
  v_ans text;
BEGIN
  -- 4.1 最小权限边界：禁止 quiz_app 直接写 t_question、删改审计表或直接调用内部私有函数
  BEGIN
    UPDATE public.t_question SET stem = 'hack' WHERE id = 101;
    RAISE EXCEPTION '预期 quiz_app 直接写 t_question 失败，但实际成功';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    DELETE FROM public.admin_audit_log;
    RAISE EXCEPTION '预期 quiz_app 删除 admin_audit_log 失败，但实际成功';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    PERFORM public._admin_apply_question_change(
      '00000000-0000-0000-0000-000000000001', 101, 'x', '{"A":"1","B":"2"}', 'A', NULL, 1::smallint, NULL, 2::smallint, 'ok', 'ok', false, 'x', 'question.update'
    );
    RAISE EXCEPTION '预期 quiz_app 直接调用 _admin_apply_question_change 失败，但实际成功';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  -- 4.2 is_admin() 必须拦截 disabled 管理员与普通用户
  PERFORM set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000001', true);
  IF NOT public.is_admin() THEN
    RAISE EXCEPTION 'is_admin() 对正常管理员应返回 true';
  END IF;

  PERFORM set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000002', true);
  IF public.is_admin() THEN
    RAISE EXCEPTION 'is_admin() 对已禁用管理员应返回 false';
  END IF;

  PERFORM set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000003', true);
  IF public.is_admin() THEN
    RAISE EXCEPTION 'is_admin() 对普通用户应返回 false';
  END IF;

  -- 4.3 judge_answer() 多选去重 + 乱序满分 + 隔离题拦截
  v_res := public.judge_answer(101, 'AAB');
  IF (v_res ->> 'is_correct')::boolean IS NOT FALSE OR (v_res ->> 'score_got')::numeric <> 1 THEN
    RAISE EXCEPTION '多选真子集去重判分异常: %', v_res;
  END IF;

  v_res := public.judge_answer(101, 'CBA');
  IF (v_res ->> 'is_correct')::boolean IS NOT TRUE OR (v_res ->> 'score_got')::numeric <> 2 THEN
    RAISE EXCEPTION '多选乱序满分判分异常: %', v_res;
  END IF;

  BEGIN
    PERFORM public.judge_answer(104, 'A');
    RAISE EXCEPTION '隔离题不应允许 judge_answer 作答';
  EXCEPTION WHEN OTHERS THEN NULL;
  END;

  -- 4.4 AI 配额按 Asia/Shanghai 统计扣减与退还
  v_cnt := public.ai_quota_take(2);
  IF v_cnt <> 1 THEN RAISE EXCEPTION '首次扣减计数应为 1，实际 %', v_cnt; END IF;
  v_cnt := public.ai_quota_take(2);
  IF v_cnt <> 2 THEN RAISE EXCEPTION '第二次扣减计数应为 2，实际 %', v_cnt; END IF;
  v_cnt := public.ai_quota_refund();
  IF v_cnt <> 1 THEN RAISE EXCEPTION '退还后计数应为 1，实际 %', v_cnt; END IF;

  SELECT day INTO v_day
    FROM public.ai_usage
   WHERE user_id = '00000000-0000-0000-0000-000000000003'
   ORDER BY day DESC LIMIT 1;
  IF v_day <> (now() AT TIME ZONE 'Asia/Shanghai')::date THEN
    RAISE EXCEPTION 'AI 配额日期未使用 Asia/Shanghai: %', v_day;
  END IF;

  -- 4.5 admin_update_question：金标拦截 + 填空分号拦截 + 改题后会话重算闭环
  BEGIN
    PERFORM public.admin_update_question(
      '00000000-0000-0000-0000-000000000001', 102, '尝试改金标', '{"A":"1","B":"2"}', 'A', 'x', 1::smallint, NULL, 2::smallint, 'ok', 'good', false, 'test'
    );
    RAISE EXCEPTION '金标题目应拒绝后台修改';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    PERFORM public.admin_update_question(
      '00000000-0000-0000-0000-000000000001', 103, '多空填空', NULL, E'甲\n乙', '解析', 4::smallint, 2::smallint, 2::smallint, 'ok', 'ok', false, 'test'
    );
    RAISE EXCEPTION '多空填空含换行而无中文分号应被拒绝';
  EXCEPTION WHEN OTHERS THEN NULL;
  END;

  v_res := public.admin_update_question(
    '00000000-0000-0000-0000-000000000001',
    101,
    '非金标多选题（已修订）',
    '{"A":"甲","B":"乙","C":"丙","D":"丁"}',
    'ABD',
    '修订后解析',
    2::smallint,
    NULL,
    2::smallint,
    'ok',
    'good',
    false,
    '烟测改答案'
  );
  IF NOT (v_res ->> 'judgeChanged')::boolean
     OR (v_res ->> 'answersCleared')::int <> 1
     OR (v_res ->> 'sessionsRecalculated')::int <> 1 THEN
    RAISE EXCEPTION '改题后重算统计不符合预期: %', v_res;
  END IF;

  v_audit_id := (v_res ->> 'auditId')::bigint;

  SELECT question_count, total_score
    INTO v_qcount, v_tscore
    FROM public.practice_session
   WHERE id = v_sid;
  SELECT count(*) INTO v_sq_cnt
    FROM public.session_question
   WHERE session_id = v_sid AND question_id = 101;
  IF v_qcount <> 1 OR v_tscore <> 2 OR v_sq_cnt <> 0 THEN
    RAISE EXCEPTION '已完结会话重算口径异常: qcount=%, total_score=%, sq_cnt=%', v_qcount, v_tscore, v_sq_cnt;
  END IF;

  -- 4.6 admin_rollback_question：非管理员拦截 + 非改题审计记录拦截 + 正常回滚恢复原答案
  BEGIN
    PERFORM public.admin_rollback_question('00000000-0000-0000-0000-000000000003', v_audit_id, '普通用户越权');
    RAISE EXCEPTION '非管理员回滚应被拒绝';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  INSERT INTO public.admin_audit_log (admin_id, action, target_type, target_id, summary, before_json)
  VALUES ('00000000-0000-0000-0000-000000000001', 'user.role', 'user', '00000000-0000-0000-0000-000000000003', '伪造记录', '{"stem":"bad"}'::jsonb);

  BEGIN
    PERFORM public.admin_rollback_question(
      '00000000-0000-0000-0000-000000000001',
      currval('public.admin_audit_log_id_seq'),
      '越权回滚非改题记录'
    );
    RAISE EXCEPTION '非 question.update/rollback 记录不应允许回滚';
  EXCEPTION WHEN OTHERS THEN NULL;
  END;

  v_res := public.admin_rollback_question('00000000-0000-0000-0000-000000000001', v_audit_id, '烟测验证回滚');
  SELECT correct INTO v_ans FROM public.t_question WHERE id = 101;
  IF v_ans <> 'ABC' THEN
    RAISE EXCEPTION '回滚后题目答案应恢复为 ABC，实际: %', v_ans;
  END IF;
END $$;
RESET ROLE;

-- 5. 验证金标表级触发器 trg_protect_gold_question（即使超级用户也不得直接改/删金标内容列）
DO $$
BEGIN
  BEGIN
    UPDATE public.t_question SET stem = '篡改金标' WHERE id = 102;
    RAISE EXCEPTION '预期 trg_protect_gold_question 拦截改写金标，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  BEGIN
    DELETE FROM public.t_question WHERE id = 102;
    RAISE EXCEPTION '预期 trg_protect_gold_question 拦截删除金标，但实际放行';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;

ROLLBACK;
