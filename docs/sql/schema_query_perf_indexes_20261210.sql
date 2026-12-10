-- ============================================================================
-- 题库高频筛选与题型统计覆盖部分索引（2026-12-10）
-- 目标：消除 QuestionService.page 按课程（cat_l1）与按章节（chapter_id）筛选及
--       group by question_type 统计时的全表顺序扫描（Index Only Scan 覆盖），
--       并在建索后刷新 t_question 统计信息与可见性映射（VM）。
-- ============================================================================

BEGIN;

CREATE INDEX IF NOT EXISTS idx_q_chapter_type_id_ok
    ON public.t_question USING btree (chapter_id, question_type, id)
    WHERE ((NOT deleted) AND (review_status = 'ok'::text));

CREATE INDEX IF NOT EXISTS idx_q_cat_l1_type_id_ok
    ON public.t_question USING btree (cat_l1, question_type, id)
    WHERE ((NOT deleted) AND (review_status = 'ok'::text));

COMMIT;

-- 必须在事务块外执行：更新规划器统计信息并标记全可见页，使 Index Only Scan 立即生效
VACUUM ANALYZE public.t_question;
