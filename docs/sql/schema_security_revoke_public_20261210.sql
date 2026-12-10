-- ============================================================================
-- 存量生产库最小权限收口迁移：撤销其余历史 SECURITY DEFINER 函数的 PUBLIC 执行权限
-- 日期：2026-12-10
-- 说明：
--   1. 不触及生产库现有表结构与 RLS 策略，仅按最小权限原则收口历史遗留函数授权；
--   2. 覆盖 finish_session / get_answer / get_question_html / get_session_review /
--      handle_feedback / pick_questions / pick_questions_for_user / submit_feedback。
-- ============================================================================

BEGIN;

DO $$
DECLARE
  v_sig text;
  v_funcs text[] := ARRAY[
    'public.finish_session(bigint, integer)',
    'public.get_answer(bigint, integer)',
    'public.get_question_html(integer)',
    'public.get_session_review(bigint)',
    'public.handle_feedback(bigint, character varying, text)',
    'public.pick_questions(integer, integer, text[], integer, integer, integer[])',
    'public.pick_questions_for_user(uuid, integer, integer, text[], integer, integer, integer[])',
    'public.submit_feedback(integer, character varying, text, character varying)'
  ];
BEGIN
  FOREACH v_sig IN ARRAY v_funcs LOOP
    IF to_regprocedure(v_sig) IS NOT NULL THEN
      EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', v_sig);
      IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'quiz_app') THEN
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO quiz_app', v_sig);
      END IF;
    END IF;
  END LOOP;
END $$;

COMMIT;
