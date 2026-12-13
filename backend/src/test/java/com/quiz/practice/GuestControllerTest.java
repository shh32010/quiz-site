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
        when(jdbc.queryForList(contains("from t_question where id = ?"), anyInt()))
                .thenReturn(List.of(java.util.Collections.singletonMap("qc_grade", "good")));
        when(jdbc.queryForObject(eq("select judge_answer(?, ?)::text"), eq(String.class), anyInt(), anyString()))
                .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2,\"correct\":\"A\",\"analysis\":\"解析\"}");
    }

    @Test
    void anonymousGuestLimitedTo20DistinctQuestionsViaAtomicLuaAndAllowsRetry() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        AtomicInteger luaCalls = new AtomicInteger(0);
        StringRedisTemplate redis = scriptableSetRedis(luaCalls);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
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
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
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

    @Test
    @SuppressWarnings("unchecked")
    void localFallbackCapacityOverflowDoesNotClearBlockedIpQuota() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RuntimeException("redis down"));

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis, 5);
        HttpServletRequest blockedIpReq = mock(HttpServletRequest.class);
        when(blockedIpReq.getRemoteAddr()).thenReturn("127.0.0.1");
        when(blockedIpReq.getHeader("X-Real-IP")).thenReturn("198.51.100.77");

        for (int qid = 1; qid <= 20; qid++) {
            assertThat(controller.answer(null, new GuestController.Req(qid, "A"), blockedIpReq).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        assertThat(controller.answer(null, new GuestController.Req(21, "A"), blockedIpReq).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // 大量其他 IP 刷题触发本地降级容量上限，绝不能重置已封顶 IP 的 20 题额度
        for (int i = 1; i <= 12; i++) {
            HttpServletRequest otherReq = mock(HttpServletRequest.class);
            when(otherReq.getRemoteAddr()).thenReturn("127.0.0.1");
            when(otherReq.getHeader("X-Real-IP")).thenReturn("203.0.113." + i);
            assertThat(controller.answer(null, new GuestController.Req(1, "A"), otherReq).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }

        assertThat(controller.answer(null, new GuestController.Req(22, "A"), blockedIpReq).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void sharesDaily200LimitWithPracticeAndRejectsBlankOrMissingQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubJudge(jdbc);
        AtomicInteger luaCalls = new AtomicInteger(0);
        StringRedisTemplate redis = scriptableSetRedis(luaCalls);
        HttpServletRequest req = mock(HttpServletRequest.class);
        UUID uid = UUID.randomUUID();
        when(jdbc.queryForList(eq("select role from profiles where id = ?"), eq(uid)))
                .thenReturn(List.of(Map.of("role", "user")));

        GuestController controller = new GuestController(jdbc, new ObjectMapper(), redis);

        // 1) 空白答案拒绝且不触发判分与扣额
        assertThatThrownBy(() -> controller.answer(null, new GuestController.Req(1, "   "), req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("请先作答");
        verify(jdbc, never()).queryForObject(eq("select judge_answer(?, ?)::text"), eq(String.class), anyInt(), anyString());

        // 2) 不存在或已下架题拒绝且不扣额
        when(jdbc.queryForList(contains("from t_question where id = ?"), eq(999999))).thenReturn(List.of());
        assertThatThrownBy(() -> controller.answer(null, new GuestController.Req(999999, "A"), req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不存在或已下架");
        assertThat(luaCalls.get()).isEqualTo(0);

        // 3) 正式刷题今日已做 195 题时，随堂自测与正式刷题共用 200 上限：仅剩 5 题额度
        when(jdbc.queryForObject(contains("from practice_answer"), eq(Integer.class), eq(uid), anyInt()))
                .thenReturn(195);
        for (int qid = 1; qid <= 5; qid++) {
            assertThat(controller.answer(uid, new GuestController.Req(qid, "A"), req).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<?> sixth = controller.answer(uid, new GuestController.Req(6, "A"), req);
        assertThat(sixth.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(String.valueOf(sixth.getBody())).contains("200 题上限");
    }
}
