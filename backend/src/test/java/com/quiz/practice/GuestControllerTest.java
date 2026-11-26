package com.quiz.practice;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 游客/随堂自测判分控制器单元测试：验证原子 Lua 脚本配额、同题重做免占、免限角色与 Redis 异常降级。
 */
class GuestControllerTest {

    /** 模拟 Redis 原子 Lua 脚本执行器，并统计真实脚本执行次数（确保未因异常静默走本地降级） */
    @SuppressWarnings("unchecked")
    private static StringRedisTemplate scriptableSetRedis(AtomicInteger scriptCalls) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        Map<String, Set<String>> store = new ConcurrentHashMap<>();

        AtomicInteger completed = new AtomicInteger(0);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String key = keys.getFirst();
            String qid = String.valueOf((Object) inv.getArgument(2));
            int limit = Integer.parseInt(String.valueOf((Object) inv.getArgument(3)));
            long ttlSec = Long.parseLong(String.valueOf((Object) inv.getArgument(4)));
            assertThat(ttlSec).isGreaterThan(0L);

            Set<String> s = store.computeIfAbsent(key, k -> new HashSet<>());
            long res;
            synchronized (s) {
                if (s.contains(qid)) {
                    res = 1L;
                } else if (s.size() >= limit) {
                    res = 0L;
                } else {
                    s.add(qid);
                    res = 1L;
                }
            }
            // 在正常返回前递增计数，确保脚本全程未抛任何异常触发本地降级
            scriptCalls.incrementAndGet();
            completed.incrementAndGet();
            return res;
        });
        return redis;
    }

    private static void stubJudge(JdbcTemplate jdbc) {
        when(jdbc.queryForObject(eq("select judge_answer(?, ?)::text"), eq(String.class), anyInt(), anyString()))
                .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2,\"correct\":\"A\",\"analysis\":\"解析\"}");
        when(jdbc.queryForObject(eq("select qc_grade from t_question where id = ?"), eq(String.class), anyInt()))
                .thenReturn("good");
    }

    @Test
    void anonymousGuestLimitedTo20DistinctQuestionsViaAtomicLuaAndAllowsRetry() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        AtomicInteger luaCalls = new AtomicInteger(0);
        StringRedisTemplate redis = scriptableSetRedis(luaCalls);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Real-IP")).thenReturn("203.0.113.10");

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);

        // 前 20 道不同题正常放行
        for (int qid = 1; qid <= 20; qid++) {
            ResponseEntity<?> resp = controller.answer(null, new GuestController.Req(qid, "A"), req);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        // 重做今天已答过的第 1 题：不占新额度，允许通过
        ResponseEntity<?> retry = controller.answer(null, new GuestController.Req(1, "B"), req);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 第 21 道新题：返回 429 拦截，且绝不调用 judge_answer
        ResponseEntity<?> blocked = controller.answer(null, new GuestController.Req(21, "A"), req);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(String.valueOf(blocked.getBody())).contains("20 题上限");
        verify(jdbc, never()).queryForObject(eq("select judge_answer(?, ?)::text"), eq(String.class), eq(21), anyString());
        // 断言全部 22 次请求均真正执行了 Redis Lua 脚本，而非因异常降级到本地内存表
        assertThat(luaCalls.get()).isEqualTo(22);
    }

    @Test
    @SuppressWarnings("unchecked")
    void loggedInAdminAndUnlimitedBypassGuestDailyLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(adminId)))
                .thenReturn(List.of(Map.of("role", "admin")));

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);
        ResponseEntity<?> resp = controller.answer(adminId, new GuestController.Req(100, "A"), req);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(), any(), any());
    }

    @Test
    void loggedInRegularUserAllowedUpTo200DistinctQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        AtomicInteger luaCalls = new AtomicInteger(0);
        StringRedisTemplate redis = scriptableSetRedis(luaCalls);
        HttpServletRequest req = mock(HttpServletRequest.class);
        UUID userId = UUID.randomUUID();

        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(userId)))
                .thenReturn(List.of(Map.of("role", "user")));

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);
        for (int qid = 1; qid <= 200; qid++) {
            assertThat(controller.answer(userId, new GuestController.Req(qid, "A"), req).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<?> blocked = controller.answer(userId, new GuestController.Req(201, "A"), req);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(String.valueOf(blocked.getBody())).contains("200 题上限");
        assertThat(luaCalls.get()).isEqualTo(201);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureFallsBackToLocalMemoryLimitInsteadOfOpeningHole() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis down"));
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Real-IP")).thenReturn("198.51.100.8");

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);

        for (int qid = 1; qid <= 20; qid++) {
            assertThat(controller.answer(null, new GuestController.Req(qid, "A"), req).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        assertThat(controller.answer(null, new GuestController.Req(21, "A"), req).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void rejectsMissingQuestionIdOrOversizedAnswer() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        GuestController controller = new GuestController(
                jdbc, new ObjectMapper(), scriptableSetRedis(new AtomicInteger()));
        HttpServletRequest req = mock(HttpServletRequest.class);

        assertThatThrownBy(() -> controller.answer(null, new GuestController.Req(null, "A"), req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("questionId");

        assertThatThrownBy(() -> controller.answer(null, new GuestController.Req(1, "x".repeat(10001)), req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("答案过长");
    }

    @Test
    void authenticatedContextReusesGrantedAuthoritiesWithoutQueryingProfilesTable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        AtomicInteger luaCalls = new AtomicInteger(0);
        StringRedisTemplate redis = scriptableSetRedis(luaCalls);
        HttpServletRequest req = mock(HttpServletRequest.class);
        UUID vipId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);
        try {
            // 1. SecurityContext 已持有 ROLE_UNLIMITED：免限放行且不查 profiles 表
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            vipId, null, List.of(
                                    new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"),
                                    new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_UNLIMITED"))));
            assertThat(controller.answer(vipId, new GuestController.Req(88, "A"), req).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(luaCalls.get()).isEqualTo(0);

            // 2. SecurityContext 已持有普通 ROLE_USER：走 Redis 200 题限额且同样不重复查 profiles 表
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            userId, null, List.of(
                                    new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
            assertThat(controller.answer(userId, new GuestController.Req(89, "A"), req).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            assertThat(luaCalls.get()).isEqualTo(1);

            verify(jdbc, never()).queryForList(contains("from profiles"), any(UUID.class));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
