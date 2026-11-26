-- ============================================================================
-- 第二阶段（P1）数据库迁移：AI 配额退还函数、知识库已发布检索下沉与高并发覆盖索引
-- 日期：2026-11-25
-- 执行方式（注意：因含 CREATE INDEX CONCURRENTLY，严禁加 psql -1 单事务标志）：
--   sudo -u postgres psql -v ON_ERROR_STOP=1 -d quiz -f /tmp/schema_p1_indexes_and_kb_20261125.sql
-- ============================================================================

-- 第一部分：唯一性前置预检、函数、列收敛、联合外键与强自检断言（短事务包裹）
BEGIN;

-- 0. 前置数据唯一性预检（避免后续 CONCURRENTLY 唯一索引留下 indisvalid=false 死索引）
DO $$
DECLARE
  v_dup_evt integer;
  v_dup_prr integer;
BEGIN
  SELECT count(*) INTO v_dup_evt
    FROM (SELECT token_hash FROM public.email_verification_token GROUP BY token_hash HAVING count(*) > 1) t;
  IF v_dup_evt > 0 THEN
    RAISE EXCEPTION 'email_verification_token 存在 % 组重复 token_hash，中止迁移', v_dup_evt;
  END IF;

  SELECT count(*) INTO v_dup_prr
    FROM (SELECT lower(username) FROM public.password_reset_request WHERE status = 'open' GROUP BY lower(username) HAVING count(*) > 1) t;
  IF v_dup_prr > 0 THEN
    RAISE EXCEPTION 'password_reset_request 存在 % 组同账号多条 open 工单，中止迁移', v_dup_prr;
  END IF;
END $$;

-- 1. 上游 AI 模型调用失败时的配额补偿退还函数（与 ai_quota_take 保持相同 UTC 自然日口径，收敛 PUBLIC 默认权限）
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
     and day = (now() at time zone 'utc')::date
  returning cnt into v_cnt;
  return coalesce(v_cnt, 0);
end $$;

REVOKE ALL ON FUNCTION public.ai_quota_refund() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.ai_quota_refund() TO quiz_app;

-- 2. 将已发布讲义的检索文本冗余收敛至 232 行的 kb_entry，避免检索扫描 3500+ 历史修订行
ALTER TABLE public.kb_entry
    ADD COLUMN IF NOT EXISTS search_text text DEFAULT ''::text NOT NULL;

UPDATE public.kb_entry e
   SET search_text = coalesce(r.search_text, '')
  FROM public.kb_revision r
 WHERE r.node_id = e.node_id
   AND r.rev_no = e.published_rev
   AND e.search_text IS DISTINCT FROM coalesce(r.search_text, '');

-- 同步触发器 1：kb_entry 新增或切换 published_rev 时自动拷贝对应修订的 search_text
CREATE OR REPLACE FUNCTION public.sync_kb_entry_search_text() RETURNS trigger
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

DROP TRIGGER IF EXISTS trg_kb_entry_sync_search_text ON public.kb_entry;
CREATE TRIGGER trg_kb_entry_sync_search_text
    BEFORE INSERT OR UPDATE OF node_id, published_rev, status
    ON public.kb_entry
    FOR EACH ROW
    EXECUTE FUNCTION public.sync_kb_entry_search_text();

-- 同步触发器 2：直接热修当前已发布版本的 kb_revision.search_text 时同步刷新 kb_entry
CREATE OR REPLACE FUNCTION public.propagate_kb_revision_search_text() RETURNS trigger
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

DROP TRIGGER IF EXISTS trg_kb_revision_propagate_search_text ON public.kb_revision;
CREATE TRIGGER trg_kb_revision_propagate_search_text
    AFTER INSERT OR UPDATE OF search_text
    ON public.kb_revision
    FOR EACH ROW
    EXECUTE FUNCTION public.propagate_kb_revision_search_text();

-- 3. 为 kb_entry 补齐指向 kb_revision(node_id, rev_no) 的联合外键，杜绝悬空发布指针
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'kb_entry_published_rev_fkey'
  ) THEN
    ALTER TABLE public.kb_entry
      ADD CONSTRAINT kb_entry_published_rev_fkey
      FOREIGN KEY (node_id, published_rev)
      REFERENCES public.kb_revision(node_id, rev_no);
  END IF;
END $$;

-- 4. 事务内强断言自检
DO $$
DECLARE
  v_mismatch integer;
BEGIN
  SELECT count(*) INTO v_mismatch
    FROM public.kb_entry e
    JOIN public.kb_revision r ON r.node_id = e.node_id AND r.rev_no = e.published_rev
   WHERE e.status = 'published'
     AND e.search_text IS DISTINCT FROM coalesce(r.search_text, '');
  IF v_mismatch > 0 THEN
    RAISE EXCEPTION 'kb_entry.search_text 回填校验失败，存在 % 条不一致记录', v_mismatch;
  END IF;
END $$;

COMMIT;

-- 第二部分：在线无阻塞构建覆盖索引与部分唯一索引（CONCURRENTLY）

-- 支撑 PracticeService.enforceDailyQuestionLimit 每日 200 题限额 Index-Only Scan（不滤 deleted_at）
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pa_user_answered_inc_q
    ON public.practice_answer USING btree (user_id, answered_at DESC) INCLUDE (question_id);

-- 支撑错题本活跃记录分页与待复习（resolved, next_review_at, question_id）精确排序扫描
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_wrong_review_active
    ON public.wrong_question USING btree (user_id, resolved, next_review_at, question_id)
    WHERE (deleted_at IS NULL);

-- 邮箱验证令牌唯一约束、60s 冷却复合索引与过期清理索引
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_evt_token_hash
    ON public.email_verification_token USING btree (token_hash);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_evt_profile_created
    ON public.email_verification_token USING btree (profile_id, created_at DESC);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_evt_created_at
    ON public.email_verification_token USING btree (created_at);

-- 密码重置令牌过期清理索引
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_prt_created_at
    ON public.password_reset_token USING btree (created_at);

-- 找回密码人工工单同账号单条 open 部分唯一索引（支撑 ON CONFLICT DO NOTHING 幂等建单）
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_prr_open_username
    ON public.password_reset_request USING btree (lower((username)::text))
    WHERE ((status)::text = 'open'::text);

-- 232 行已发布讲义轻量三元组 GIN 索引
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_kb_entry_search_trgm
    ON public.kb_entry USING gin (search_text public.gin_trgm_ops);

-- 第三部分：校验全部新建索引均处于有效（indisvalid = true）状态
DO $$
DECLARE
  v_valid_cnt integer;
BEGIN
  SELECT count(*) INTO v_valid_cnt
    FROM pg_index ix
    JOIN pg_class ic ON ic.oid = ix.indexrelid
    JOIN pg_namespace ns ON ns.oid = ic.relnamespace
   WHERE ns.nspname = 'public'
     AND ix.indisvalid
     AND ic.relname IN (
       'idx_pa_user_answered_inc_q',
       'idx_wrong_review_active',
       'ux_evt_token_hash',
       'idx_evt_profile_created',
       'idx_evt_created_at',
       'idx_prt_created_at',
       'ux_prr_open_username',
       'idx_kb_entry_search_trgm'
     );
  IF v_valid_cnt <> 8 THEN
    RAISE EXCEPTION '新增索引有效性校验失败：预期 8 个有效索引，实际有效 % 个', v_valid_cnt;
  END IF;
END $$;

-- 第四部分：新索引全部验证生效后，在线无阻塞移除已被完全覆盖的 3 个冗余旧索引
DROP INDEX CONCURRENTLY IF EXISTS public.idx_evt_hash;
DROP INDEX CONCURRENTLY IF EXISTS public.idx_evt_profile;
DROP INDEX CONCURRENTLY IF EXISTS public.idx_wrong_question_user_active;

