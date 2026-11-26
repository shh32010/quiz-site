package com.quiz.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 认证控制器单元测试：验证改密不篡改 JPA 托管实体（避免 Hibernate 二次全列覆盖更新）且签发新版本令牌。
 */
class AuthControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void changePasswordUpdatesViaJdbcWithoutMutatingManagedEntity() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);

        UUID uid = UUID.randomUUID();
        User u = new User();
        u.setId(uid);
        u.setUsername("student");
        u.setRole("user");
        u.setPasswordHash("old-hash");
        u.setTokenVersion(2);

        when(users.findById(uid)).thenReturn(Optional.of(u));
        when(encoder.matches("oldPass123", "old-hash")).thenReturn(true);
        when(encoder.matches("newPass456", "old-hash")).thenReturn(false);
        when(encoder.encode("newPass456")).thenReturn("new-hash");

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification);
        ResponseEntity<?> resp = controller.changePassword(uid, new AuthController.ChangePasswordReq("oldPass123", "newPass456"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        assertThat(body.get("ok")).isEqualTo(true);

        // 签发的新令牌版本应为 3
        JwtService.TokenInfo parsed = jwt.parse(String.valueOf(body.get("token")));
        assertThat(parsed).isNotNull();
        assertThat(parsed.version()).isEqualTo(3);

        // 托管实体本身未被就地修改，避免事务提交时触发 Hibernate 二次 UPDATE
        assertThat(u.getPasswordHash()).isEqualTo("old-hash");
        assertThat(u.getTokenVersion()).isEqualTo(2);
        verify(jdbc).update(contains("update profiles set password_hash = ?, token_version = ?"), eq("new-hash"), eq(3), eq(uid));
        verify(jdbc).update(contains("update password_reset_token set used_at = now()"), eq(uid));
    }

    @Test
    void loginChecksDummyBcryptWhenUserNotFoundToPreventTimingEnumeration() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);

        when(encoder.encode(anyString())).thenReturn("$2a$10$7EqJtq98hPqEX7fNZaFWoOHiZ/0x5J4nN9vH1t1J9g1k7tX8Z3K6u");
        when(users.findByUsernameIgnoreCase("nonexistent")).thenReturn(Optional.empty());

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification, null);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("10.0.0.1");

        ResponseEntity<?> resp = controller.login(new AuthController.LoginReq("nonexistent", "wrongPass"), req);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // 账号不存在时依然执行一次 BCrypt.matches，抹平响应时序差异
        verify(encoder, times(1)).matches(eq("wrongPass"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void loginLocksAccountAfter5ConsecutiveFailuresAndIgnoresForgedXForwardedFor() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        Map<String, AtomicLong> counter = new ConcurrentHashMap<>();
        when(valOps.get(anyString())).thenAnswer(inv -> {
            AtomicLong v = counter.get(inv.getArgument(0));
            return v == null ? null : String.valueOf(v.get());
        });
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(), any()))
                .thenAnswer(inv -> {
                    java.util.List<String> keys = inv.getArgument(1);
                    String key = keys.getFirst();
                    return counter.computeIfAbsent(key, k -> new AtomicLong(0)).incrementAndGet();
                });
        when(redis.delete(anyString())).thenAnswer(inv -> {
            counter.remove(inv.getArgument(0));
            return true;
        });

        UUID uid = UUID.randomUUID();
        User u = new User();
        u.setId(uid);
        u.setUsername("alice");
        u.setRole("user");
        u.setPasswordHash("real-hash");

        when(encoder.encode(anyString())).thenReturn("dummy-hash");
        when(users.findByUsernameIgnoreCase("alice")).thenReturn(Optional.of(u));
        when(encoder.matches("badPass", "real-hash")).thenReturn(false);
        when(encoder.matches("goodPass", "real-hash")).thenReturn(true);

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification, redis);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Forwarded-For")).thenReturn("1.2.3.4, 5.6.7.8");
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");

        // 先测第 1 次失败后第 2 次输对密码 -> 成功登录且清零失败计数，且忽略伪造的 X-Forwarded-For
        assertThat(controller.login(new AuthController.LoginReq("alice", "badPass"), req).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        ResponseEntity<?> okResp = controller.login(new AuthController.LoginReq("alice", "goodPass"), req);
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(jdbc).update(contains("update profiles set last_ip = ?"), eq("127.0.0.1"), eq(uid));

        // 连续 5 次输错密码后该客户端 IP 进入 15 分钟冷却，第 6 次即使密码正确也返回 429；但其他正常 IP 的真实用户不受锁号 DoS 影响
        for (int i = 0; i < 5; i++) {
            assertThat(controller.login(new AuthController.LoginReq("alice", "badPass"), req).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        ResponseEntity<?> lockedResp = controller.login(new AuthController.LoginReq("alice", "goodPass"), req);
        assertThat(lockedResp.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        HttpServletRequest otherIpReq = mock(HttpServletRequest.class);
        when(otherIpReq.getHeader("X-Real-IP")).thenReturn("203.0.113.99");
        assertThat(controller.login(new AuthController.LoginReq("alice", "goodPass"), otherIpReq).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
