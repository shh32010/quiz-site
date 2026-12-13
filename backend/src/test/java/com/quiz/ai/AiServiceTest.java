package com.quiz.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AI 服务单元测试：验证作答归属门控、引导模式无解析隔离（guide_v2）、缓存阅读日配额防爬、短事务解耦与错误脱敏。
 */
class AiServiceTest {

    private static TransactionTemplate recordingTx(AtomicBoolean inTx) {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            inTx.set(true);
            try {
                return cb.doInTransaction(mock(TransactionStatus.class));
            } finally {
                inTx.set(false);
            }
        });
        return tx;
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate scriptableRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        Map<String, Set<String>> store = new ConcurrentHashMap<>();
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String key = keys.getFirst();
            String qid = String.valueOf((Object) inv.getArgument(2));
            int limit = Integer.parseInt(String.valueOf((Object) inv.getArgument(3)));
            Set<String> s = store.computeIfAbsent(key, k -> new HashSet<>());
            synchronized (s) {
                if (s.contains(qid)) return 1L;
                if (s.size() >= limit) return 0L;
                s.add(qid);
                return 1L;
            }
        });
        return redis;
    }

    private static void stubRegularAnsweredUser(JdbcTemplate jdbc, UUID uid, int questionId, boolean answered) {
        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(uid)))
                .thenReturn(List.of(Map.of("role", "user")));
        when(jdbc.queryForObject(contains("from practice_answer"), eq(Boolean.class), eq(uid), eq(questionId), eq(uid), eq(questionId)))
                .thenReturn(answered);
    }

    @Test
    void explainAndVariantRejectUnansweredQuestionBeforeReadingCache() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();
        stubRegularAnsweredUser(jdbc, uid, 1001, false);

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat");

        assertThatThrownBy(() -> service.explain(uid, 1001, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("先作答");

        assertThatThrownBy(() -> service.variant(uid, 1001))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("先作答");

        // 未作答拦截发生在查 ai_explain_cache 之前，防止借缓存套取解析
        verify(jdbc, never()).queryForList(contains("from ai_explain_cache"), anyInt(), anyString());
    }

    @Test
    void guideModeAllowsUnansweredUserWithoutExposingAnalysisOrAnswerAndUsesGuideV2Key() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicBoolean inTx = new AtomicBoolean(false);
        TransactionTemplate tx = recordingTx(inTx);
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(uid)))
                .thenReturn(List.of(Map.of("role", "user")));
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(1005), eq("guide_v2")))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(1005)))
                .thenReturn(List.of(Map.of("stem", "进程与线程的区别", "option_json", "{\"A\":\"选项A\"}")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString())))
                .thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        AtomicReference<String> capturedUserPrompt = new AtomicReference<>("");
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                capturedUserPrompt.set(user);
                return "思考引导：先回忆资源分配单位";
            }
        };

        Map<String, Object> res = service.explain(uid, 1005, "guide");
        assertThat(res.get("content")).isEqualTo("思考引导：先回忆资源分配单位");
        // 核心红线断言：引导模式的 Prompt 不得包含官方解析与正确答案字样
        assertThat(capturedUserPrompt.get()).contains("进程与线程的区别");
        assertThat(capturedUserPrompt.get()).doesNotContain("官方解析");
        assertThat(capturedUserPrompt.get()).doesNotContain("答案：");
        verify(jdbc).update(contains("insert into ai_explain_cache"), eq(1005), eq("guide_v2"), anyString(), eq("deepseek-chat"));
    }

    @Test
    void explainCacheHitSkipsGenerationQuotaButEnforces200DailyDistinctReadLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicBoolean inTx = new AtomicBoolean(false);
        TransactionTemplate tx = recordingTx(inTx);
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(uid)))
                .thenReturn(List.of(Map.of("role", "user")));
        when(jdbc.queryForObject(contains("from practice_answer"), eq(Boolean.class), eq(uid), anyInt(), eq(uid), anyInt()))
                .thenReturn(true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), anyInt(), eq("explain")))
                .thenReturn(List.of(Map.of("answer_md", "已有讲解", "model", "deepseek-chat")));

        AtomicBoolean modelCalled = new AtomicBoolean(false);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                modelCalled.set(true);
                return "不应调用";
            }
        };

        // 前 200 道不同缓存题正常读取且不扣生成配额
        for (int qid = 1; qid <= 200; qid++) {
            Map<String, Object> res = service.explain(uid, qid, "explain");
            assertThat(res.get("cached")).isEqualTo(true);
        }
        // 同一道题重复查看不占新名额
        assertThat(service.explain(uid, 1, "explain").get("content")).isEqualTo("已有讲解");

        // 第 201 道不同题触发缓存防爬上限拦截
        assertThatThrownBy(() -> service.explain(uid, 201, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("200 题上限");

        assertThat(modelCalled.get()).isFalse();
        verify(tx, never()).execute(any());
        verify(jdbc, never()).queryForObject(contains("ai_quota_take"), eq(Integer.class));
    }

    @Test
    void explainCallsModelOutsideTransactionAfterTakingQuota() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicBoolean inTx = new AtomicBoolean(false);
        TransactionTemplate tx = recordingTx(inTx);
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();

        stubRegularAnsweredUser(jdbc, uid, 1002, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(1002), eq("explain")))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(1002)))
                .thenReturn(List.of(Map.of("stem", "测试题干", "option_json", "{}", "analysis", "测试解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString())))
                .thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        AtomicBoolean modelSawOpenTx = new AtomicBoolean(true);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                modelSawOpenTx.set(inTx.get());
                return "新生成讲解";
            }
        };

        Map<String, Object> res = service.explain(uid, 1002, "explain");

        assertThat(res.get("cached")).isEqualTo(false);
        assertThat(res.get("content")).isEqualTo("新生成讲解");
        assertThat(modelSawOpenTx.get()).isFalse();

        InOrder order = inOrder(tx, jdbc);
        order.verify(tx).execute(any());
        order.verify(jdbc).update(contains("insert into ai_explain_cache"), eq(1002), eq("explain"), eq("新生成讲解"), eq("deepseek-chat"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void weeklyEnforcesQuotaAndCachesResultInRedis() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicBoolean inTx = new AtomicBoolean(false);
        TransactionTemplate tx = recordingTx(inTx);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from wrong_question w"), eq(uid)))
                .thenReturn(List.of(Map.of("wrongCount", 3, "stem", "TCP 三次握手", "catL1", "A3", "catL3", "传输层")));
        when(valueOps.get(anyString())).thenReturn(null).thenReturn("缓存周报");
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString())))
                .thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        AtomicBoolean modelSawOpenTx = new AtomicBoolean(true);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                modelSawOpenTx.set(inTx.get());
                return "最新周报";
            }
        };

        Map<String, Object> first = service.weekly(uid);
        assertThat(first.get("content")).isEqualTo("最新周报");
        assertThat(first.get("cached")).isEqualTo(false);
        assertThat(modelSawOpenTx.get()).isFalse();
        verify(jdbc, times(1)).queryForObject("select ai_quota_take(50)", Integer.class);
        verify(valueOps).set(startsWith("quiz:ai:weekly:" + uid + ":"), eq("最新周报"), any(Duration.class));

        Map<String, Object> second = service.weekly(uid);
        assertThat(second.get("content")).isEqualTo("缓存周报");
        assertThat(second.get("cached")).isEqualTo(true);
        verify(jdbc, times(1)).queryForObject("select ai_quota_take(50)", Integer.class);
    }

    @Test
    void weeklyWithNoWrongsSkipsQuotaAndModel() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from wrong_question w"), eq(uid))).thenReturn(List.of());

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat");
        Map<String, Object> res = service.weekly(uid);

        assertThat(res.get("count")).isEqualTo(0);
        verify(tx, never()).execute(any());
        verify(jdbc, never()).queryForObject(contains("ai_quota_take"), eq(Integer.class));
    }

    @Test
    void explainHidesUpstreamInternalErrorDetails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();

        stubRegularAnsweredUser(jdbc, uid, 1003, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(1003), eq("explain"))).thenReturn(List.of());
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(1003)))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "analysis", "解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString()))).thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "http://127.0.0.1:1", "secret-token-xyz", "deepseek-chat");

        assertThatThrownBy(() -> service.explain(uid, 1003, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("AI 服务暂时不可用，请稍后重试")
                .hasMessageNotContaining("127.0.0.1")
                .hasMessageNotContaining("secret");
        // 上游调用失败时必须退还已预扣的 1 次当日配额
        verify(jdbc).queryForObject("select ai_quota_refund()", Integer.class);
    }

    @Test
    void singleFlightCoalescesConcurrentRequestsForSameUncachedQuestion() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid1 = UUID.randomUUID();
        UUID uid2 = UUID.randomUUID();

        stubRegularAnsweredUser(jdbc, uid1, 2001, true);
        stubRegularAnsweredUser(jdbc, uid2, 2001, true);
        java.util.concurrent.CountDownLatch followerCheckedCache = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger cacheReads = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<String> persistedCache = new java.util.concurrent.atomic.AtomicReference<>();
        when(jdbc.update(contains("insert into ai_explain_cache"), eq(2001), eq("explain"), anyString(), anyString()))
                .thenAnswer(inv -> {
                    persistedCache.set(inv.getArgument(2));
                    return 1;
                });
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(2001), eq("explain")))
                .thenAnswer(inv -> {
                    // Leader 首次查 + Leader double-check 共 2 次；第 3 次说明 Follower 已进入缓存未命中路径即将挂载到 inflight
                    if (cacheReads.incrementAndGet() >= 3) {
                        followerCheckedCache.countDown();
                    }
                    String cached = persistedCache.get();
                    return cached == null ? List.of() : List.of(Map.of("content", cached));
                });
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(2001)))
                .thenReturn(List.of(Map.of("stem", "并发题干", "option_json", "{}", "analysis", "解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString()))
                .thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        java.util.concurrent.CountDownLatch modelEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseModel = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger modelCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                modelCalls.incrementAndGet();
                modelEntered.countDown();
                try {
                    releaseModel.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "合并生成的讲解";
            }
        };

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> service.explain(uid1, 2001, "explain"));
            assertThat(modelEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            java.util.concurrent.atomic.AtomicReference<Thread> followerThread = new java.util.concurrent.atomic.AtomicReference<>();
            var f2 = pool.submit(() -> {
                followerThread.set(Thread.currentThread());
                return service.explain(uid2, 2001, "explain");
            });
            assertThat(followerCheckedCache.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // 等待 Follower 线程实际进入 inflight future.get(...) 阻塞态后再放行 Leader，彻底消除线程调度抖动
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                Thread ft = followerThread.get();
                if (ft != null && (ft.getState() == Thread.State.WAITING || ft.getState() == Thread.State.TIMED_WAITING)) {
                    break;
                }
                Thread.onSpinWait();
            }
            releaseModel.countDown();

            Map<String, Object> r1 = f1.get(5, java.util.concurrent.TimeUnit.SECONDS);
            Map<String, Object> r2 = f2.get(5, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(r1.get("content")).isEqualTo("合并生成的讲解");
            assertThat(r2.get("content")).isEqualTo("合并生成的讲解");
            // 两个并发请求仅触发 1 次模型调用与 1 次配额扣减
            assertThat(modelCalls.get()).isEqualTo(1);
            verify(jdbc, times(1)).queryForObject("select ai_quota_take(50)", Integer.class);
        }
    }

    @Test
    void singleFlightAllowsFollowerToTakeOverWhenLeaderFailsPersonalQuota() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID exhaustedUser = UUID.randomUUID();
        UUID normalUser = UUID.randomUUID();

        java.util.concurrent.CountDownLatch leaderEnteredTx = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowLeaderFail = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch followerReady = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger cacheReads = new java.util.concurrent.atomic.AtomicInteger(0);

        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        StringRedisTemplate redis = scriptableRedis();
        stubRegularAnsweredUser(jdbc, exhaustedUser, 2002, true);
        stubRegularAnsweredUser(jdbc, normalUser, 2002, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(2002), eq("explain")))
                .thenAnswer(inv -> {
                    if (cacheReads.incrementAndGet() == 3) {
                        followerReady.countDown();
                    }
                    return List.of();
                });
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(2002)))
                .thenReturn(List.of(Map.of("stem", "接棒题干", "option_json", "{}", "analysis", "解析")));

        java.util.concurrent.atomic.AtomicReference<String> currentTxUid = new java.util.concurrent.atomic.AtomicReference<>("");
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString()))
                .thenAnswer(inv -> {
                    String u = inv.getArgument(2);
                    currentTxUid.set(u);
                    return "";
                });
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenAnswer(inv -> {
            if (exhaustedUser.toString().equals(currentTxUid.get())) {
                leaderEnteredTx.countDown();
                allowLeaderFail.await(3, java.util.concurrent.TimeUnit.SECONDS);
                throw new org.springframework.dao.DataIntegrityViolationException("今日 AI 答疑次数已达上限（50 次/天）");
            }
            return 1;
        });

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                return "接棒成功生成的讲解";
            }
        };

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var fLeader = pool.submit(() -> service.explain(exhaustedUser, 2002, "explain"));
            assertThat(leaderEnteredTx.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            var fFollower = pool.submit(() -> service.explain(normalUser, 2002, "explain"));
            assertThat(followerReady.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Thread.yield();
            allowLeaderFail.countDown();

            assertThatThrownBy(() -> fLeader.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("50 次/天");
            Map<String, Object> followerRes = fFollower.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(followerRes.get("content")).isEqualTo("接棒成功生成的讲解");
        }
    }

    @Test
    void explainEnforcesDailyGlobalLimitBeforeTakingUserQuotaOrCallingModel() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();
        stubRegularAnsweredUser(jdbc, uid, 3001, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(3001), eq("explain"))).thenReturn(List.of());
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(3001)))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "analysis", "解析")));
        when(jdbc.queryForObject(contains("sum(cnt)"), eq(Integer.class))).thenReturn(10);

        AtomicBoolean modelCalled = new AtomicBoolean(false);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat", 10) {
            @Override
            protected String callModel(String system, String user) {
                modelCalled.set(true);
                return "不应调用";
            }
        };

        assertThatThrownBy(() -> service.explain(uid, 3001, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("全站");
        assertThat(modelCalled.get()).isFalse();
        verify(jdbc, never()).queryForObject(contains("ai_quota_take"), eq(Integer.class));
    }

    @Test
    void explainSkipsPersistingCacheWhenQuestionChangesOrQuarantinesDuringModelCall() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();
        stubRegularAnsweredUser(jdbc, uid, 3002, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(3002), eq("explain"))).thenReturn(List.of());
        // 模型调用前读到旧解析，模型调用后管理员修改了解析（第二次复查返回新行）
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(3002)))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "analysis", "旧错误解析")))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "analysis", "新正确解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString()))).thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                return "基于旧解析的讲解";
            }
        };

        Map<String, Object> res = service.explain(uid, 3002, "explain");
        assertThat(res.get("content")).isEqualTo("基于旧解析的讲解");
        verify(jdbc, never()).update(contains("insert into ai_explain_cache"), anyInt(), anyString(), anyString(), anyString());
    }

    @Test
    void localReadFallbackOverflowPreservesCappedUserLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis down"));
        when(jdbc.queryForList(eq("select role from profiles where id = ?"), any(UUID.class)))
                .thenReturn(List.of(Map.of("role", "user")));
        when(jdbc.queryForObject(contains("from practice_answer"), eq(Boolean.class), any(UUID.class), anyInt(), any(UUID.class), anyInt()))
                .thenReturn(true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), anyInt(), eq("explain")))
                .thenReturn(List.of(Map.of("answer_md", "已有讲解", "model", "deepseek-chat")));

        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat", 2000, 3);

        UUID cappedUser = UUID.randomUUID();
        for (int qid = 1; qid <= 200; qid++) {
            assertThat(service.explain(cappedUser, qid, "explain").get("cached")).isEqualTo(true);
        }
        assertThatThrownBy(() -> service.explain(cappedUser, 201, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("200 题上限");

        // 其他账号刷阅读触发容量上限 3，不能清空 cappedUser 的 200 题上限
        for (int i = 0; i < 6; i++) {
            assertThat(service.explain(UUID.randomUUID(), 1, "explain").get("cached")).isEqualTo(true);
        }
        assertThatThrownBy(() -> service.explain(cappedUser, 202, "explain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("200 题上限");
    }

    @Test
    void weeklyCoalescesConcurrentRequestsViaSingleFlight() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from wrong_question w"), eq(uid)))
                .thenReturn(List.of(Map.of("wrongCount", 3, "stem", "TCP 三次握手", "catL1", "A3", "catL3", "传输层")));
        when(valueOps.get(anyString())).thenReturn(null);
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString()))).thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        var modelEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseModel = new java.util.concurrent.CountDownLatch(1);
        var modelCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                modelCalls.incrementAndGet();
                modelEntered.countDown();
                try {
                    releaseModel.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "并发合并周报";
            }
        };

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> service.weekly(uid));
            assertThat(modelEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var f2 = pool.submit(() -> service.weekly(uid));
            Thread.sleep(80);
            releaseModel.countDown();

            assertThat(f1.get(5, java.util.concurrent.TimeUnit.SECONDS).get("content")).isEqualTo("并发合并周报");
            assertThat(f2.get(5, java.util.concurrent.TimeUnit.SECONDS).get("content")).isEqualTo("并发合并周报");
            assertThat(modelCalls.get()).isEqualTo(1);
            verify(jdbc, times(1)).queryForObject("select ai_quota_take(50)", Integer.class);
        }
    }

    @Test
    void variantValidatesJsonBeforeCachingAndStripsCodeFence() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid = UUID.randomUUID();
        stubRegularAnsweredUser(jdbc, uid, 4001, true);
        stubRegularAnsweredUser(jdbc, uid, 4002, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), anyInt())).thenReturn(List.of());
        when(jdbc.queryForList(contains("from t_question"), anyInt()))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "correct", "A", "analysis", "解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString()))).thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        // 1) 非 JSON 文本不得写入永久缓存
        AiService invalidService = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                return "抱歉，暂时无法生成标准格式变式题。";
            }
        };
        invalidService.variant(uid, 4001);
        verify(jdbc, never()).update(contains("insert into ai_explain_cache"), eq(4001), anyString(), anyString());

        // 2) 带 ```json 围栏的合法 JSON 需剥离围栏并写入规范化 JSON
        AiService fencedService = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                return "```json\n{\"stem\":\"新题干\",\"options\":{\"A\":\"1\",\"B\":\"2\"},\"answer\":\"A\",\"explanation\":\"解析\"}\n```";
            }
        };
        fencedService.variant(uid, 4002);
        verify(jdbc).update(contains("insert into ai_explain_cache"), eq(4002),
                argThat((String s) -> s != null && !s.contains("```") && s.contains("\"stem\":\"新题干\"")),
                eq("deepseek-chat"));
    }

    @Test
    void singleFlightReleasesFollowersImmediatelyWhenLeaderThrowsError() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TransactionTemplate tx = recordingTx(new AtomicBoolean(false));
        StringRedisTemplate redis = scriptableRedis();
        UUID uid1 = UUID.randomUUID();
        UUID uid2 = UUID.randomUUID();
        stubRegularAnsweredUser(jdbc, uid1, 4003, true);
        stubRegularAnsweredUser(jdbc, uid2, 4003, true);
        when(jdbc.queryForList(contains("from ai_explain_cache"), eq(4003), eq("explain"))).thenReturn(List.of());
        when(jdbc.queryForList(contains("review_status = 'ok'"), eq(4003)))
                .thenReturn(List.of(Map.of("stem", "题干", "option_json", "{}", "analysis", "解析")));
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString())).thenReturn("");
        when(jdbc.queryForObject("select ai_quota_take(50)", Integer.class)).thenReturn(1);

        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        AiService service = new AiService(jdbc, tx, new ObjectMapper(), redis,
                "https://api.deepseek.com", "test-key", "deepseek-chat") {
            @Override
            protected String callModel(String system, String user) {
                entered.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("simulated fatal error");
            }
        };

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> service.explain(uid1, 4003, "explain"));
            assertThat(entered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var f2 = pool.submit(() -> service.explain(uid2, 4003, "explain"));
            Thread.sleep(80);
            release.countDown();

            assertThatThrownBy(() -> f1.get(3, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AssertionError.class);
            assertThatThrownBy(() -> f2.get(3, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
        }
    }
}
