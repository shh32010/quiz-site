-- P2 金标防误改触发器优化迁移（2026-11-26）
-- 1. 将 info_text_content_id 与 has_image（题目富文本/配图关联与展示开关列）纳入不可篡改保护范围，并锁定 search_path；
-- 2. 为触发器增加 WHEN (OLD.is_golden IS TRUE) 行级前置条件，裁剪 99.6% 非金标题目的常规更新/删除触发器调用开销；
-- 3. 事务内包含自检断言，任何断言失败自动回滚。

BEGIN;

CREATE OR REPLACE FUNCTION public.protect_gold_question() RETURNS trigger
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

DROP TRIGGER IF EXISTS trg_protect_gold_question ON public.t_question;
CREATE TRIGGER trg_protect_gold_question
BEFORE UPDATE OR DELETE ON public.t_question
FOR EACH ROW
WHEN (OLD.is_golden IS TRUE)
EXECUTE FUNCTION public.protect_gold_question();

DO $$
DECLARE
    gid integer;
    blocked boolean := false;
BEGIN
    SELECT id INTO gid FROM public.t_question WHERE is_golden IS TRUE LIMIT 1;
    IF gid IS NULL THEN
        RAISE EXCEPTION 'no golden question found';
    END IF;

    -- 1. 允许调整章节/分类列（等值更新验证放行）
    UPDATE public.t_question SET chapter_id = chapter_id, cat_l1 = cat_l1 WHERE id = gid;

    -- 2. 修改题干必须被拦
    BEGIN
        UPDATE public.t_question SET stem = stem || 'x' WHERE id = gid;
    EXCEPTION WHEN insufficient_privilege THEN
        blocked := true;
    END;
    IF NOT blocked THEN
        RAISE EXCEPTION 'trigger did not block stem update';
    END IF;

    -- 3. 修改 info_text_content_id（配图关联）必须被拦
    blocked := false;
    BEGIN
        UPDATE public.t_question
           SET info_text_content_id = coalesce(info_text_content_id, 0) + 1
         WHERE id = gid;
    EXCEPTION WHEN insufficient_privilege THEN
        blocked := true;
    END;
    IF NOT blocked THEN
        RAISE EXCEPTION 'trigger did not block info_text_content_id update';
    END IF;

    -- 4. 修改 has_image（配图展示开关）必须被拦
    blocked := false;
    BEGIN
        UPDATE public.t_question
           SET has_image = NOT has_image
         WHERE id = gid;
    EXCEPTION WHEN insufficient_privilege THEN
        blocked := true;
    END;
    IF NOT blocked THEN
        RAISE EXCEPTION 'trigger did not block has_image update';
    END IF;

    -- 5. 删除金标题必须被拦
    blocked := false;
    BEGIN
        DELETE FROM public.t_question WHERE id = gid;
    EXCEPTION WHEN insufficient_privilege THEN
        blocked := true;
    END;
    IF NOT blocked THEN
        RAISE EXCEPTION 'trigger did not block delete';
    END IF;
END;
$$;

COMMIT;
