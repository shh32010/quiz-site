package com.quiz.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查：确认应用存活 + 数据库可达（并探测可选 Redis 状态，Redis 降级不影响整体存活）。
 * 题量计数使用 60 秒内存短缓存并与线上口径保持一致（仅统计 review_status = 'ok'），避免公网探针高频全表扫描；
 * 数据库异常时返回 503 且不向公网透传底层错误详情。
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);
    private static final long COUNT_CACHE_TTL_MS = 60_000L;

    private record CachedCount(int value, long fetchedAtMs) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final StringRedisTemplate redis;
    private volatile CachedCount cachedCount;

    public HealthController(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC(), null);
    }

    @Autowired
    public HealthController(JdbcTemplate jdbc, @Nullable StringRedisTemplate redis) {
        this(jdbc, Clock.systemUTC(), redis);
    }

    HealthController(JdbcTemplate jdbc, Clock clock) {
        this(jdbc, clock, null);
    }

    HealthController(JdbcTemplate jdbc, Clock clock, @Nullable StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.redis = redis;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("time", OffsetDateTime.now(clock).toString());
        try {
            Integer one = jdbc.queryForObject("select 1", Integer.class);
            boolean reachable = one != null && one == 1;
            if (!reachable) {
                body.put("ok", false);
                body.put("db", Map.of("reachable", false));
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
            }
            int questions = loadActiveQuestionCount();
            body.put("db", Map.of("reachable", true, "activeQuestions", questions));
            if (redis != null) {
                body.put("redis", Map.of("reachable", checkRedisReachable()));
            }
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.warn("健康检查数据库不可达: {}", e.getMessage());
            body.put("ok", false);
            body.put("db", Map.of("reachable", false));
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
    }

    private boolean checkRedisReachable() {
        try {
            String pong = redis.execute((RedisCallback<String>) RedisConnectionCommands::ping);
            return pong != null && !pong.isBlank();
        } catch (Exception e) {
            log.warn("健康检查 Redis 探测失败（系统将按降级模式运行）: {}", e.getMessage());
            return false;
        }
    }

    private int loadActiveQuestionCount() {
        long nowMs = clock.millis();
        CachedCount snap = cachedCount;
        if (snap != null && nowMs - snap.fetchedAtMs() < COUNT_CACHE_TTL_MS) {
            return snap.value();
        }
        Integer count = jdbc.queryForObject(
                "select count(*) from t_question where not deleted and review_status = 'ok'",
                Integer.class);
        int normalized = count == null ? 0 : count;
        cachedCount = new CachedCount(normalized, nowMs);
        return normalized;
    }
}
