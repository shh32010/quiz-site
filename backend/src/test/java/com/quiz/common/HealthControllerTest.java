package com.quiz.common;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * 健康检查控制器单元测试：验证数据库异常返回 503 且不泄露底层错误信息，以及题量统计 60 秒缓存。
 */
class HealthControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void returnsOkWithAlignedActiveQuestionCountAndCachesCountWithinTtl() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select 1", Integer.class)).thenReturn(1);
        when(jdbc.queryForObject(
                "select count(*) from t_question where not deleted and review_status = 'ok'",
                Integer.class))
                .thenReturn(44323, 44325);

        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-10T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        HealthController controller = new HealthController(jdbc, clock);

        // 首次探活：真实查库并缓存 activeQuestions
        ResponseEntity<Map<String, Object>> r1 = controller.health();
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> db1 = (Map<String, Object>) r1.getBody().get("db");
        assertThat(db1.get("reachable")).isEqualTo(true);
        assertThat(db1.get("activeQuestions")).isEqualTo(44323);

        // 30 秒后再次探活：select 1 仍实时执行，但 count(*) 命中 60 秒缓存
        nowRef.set(nowRef.get().plusSeconds(30));
        ResponseEntity<Map<String, Object>> r2 = controller.health();
        Map<String, Object> db2 = (Map<String, Object>) r2.getBody().get("db");
        assertThat(db2.get("activeQuestions")).isEqualTo(44323);

        verify(jdbc, times(2)).queryForObject("select 1", Integer.class);
        verify(jdbc, times(1)).queryForObject(
                "select count(*) from t_question where not deleted and review_status = 'ok'",
                Integer.class);

        // 超过 60 秒 TTL 后再次探活：触发刷新并拿到新值
        nowRef.set(nowRef.get().plusSeconds(31));
        ResponseEntity<Map<String, Object>> r3 = controller.health();
        Map<String, Object> db3 = (Map<String, Object>) r3.getBody().get("db");
        assertThat(db3.get("activeQuestions")).isEqualTo(44325);

        verify(jdbc, times(3)).queryForObject("select 1", Integer.class);
        verify(jdbc, times(2)).queryForObject(
                "select count(*) from t_question where not deleted and review_status = 'ok'",
                Integer.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void returns503WithoutLeakingInternalErrorMessageWhenDbFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select 1", Integer.class))
                .thenThrow(new RuntimeException("FATAL: password authentication failed for user quiz_app at 127.0.0.1:5432"));

        HealthController controller = new HealthController(jdbc);
        ResponseEntity<Map<String, Object>> resp = controller.health();

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().get("ok")).isEqualTo(false);
        Map<String, Object> db = (Map<String, Object>) resp.getBody().get("db");
        assertThat(db.get("reachable")).isEqualTo(false);
        assertThat(db).doesNotContainKey("error");
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsRedisReachabilityWhileKeeping200OnRedisDegradation() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select 1", Integer.class)).thenReturn(1);
        when(jdbc.queryForObject(contains("from t_question"), eq(Integer.class))).thenReturn(100);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class)))
                .thenReturn("PONG")
                .thenThrow(new RuntimeException("redis timeout"));

        HealthController controller = new HealthController(jdbc, redis);

        ResponseEntity<Map<String, Object>> okResp = controller.health();
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((Map<String, Object>) okResp.getBody().get("redis")).containsEntry("reachable", true);

        // Redis 降级时服务本身仍存活，健康检查返回 200 并标记 redis.reachable=false
        ResponseEntity<Map<String, Object>> degradedResp = controller.health();
        assertThat(degradedResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((Map<String, Object>) degradedResp.getBody().get("redis")).containsEntry("reachable", false);
    }
}
