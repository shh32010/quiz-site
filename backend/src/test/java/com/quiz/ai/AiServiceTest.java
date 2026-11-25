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
    }
}
