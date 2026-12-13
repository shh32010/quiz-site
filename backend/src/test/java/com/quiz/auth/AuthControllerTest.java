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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 认证控制器单元测试：验证改密不篡改 JPA 托管实体（避免 Hibernate 二次全列覆盖更新）且签发新版本令牌。
 */
class AuthControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void changePasswordRunsBcryptOutsideTxAndAtomicallyIncrementsTokenVersion() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        AtomicBoolean inTx = new AtomicBoolean(false);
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

        UUID uid = UUID.randomUUID();
        User u = new User();
        u.setId(uid);
        u.setUsername("student");
        u.setRole("user");
        u.setPasswordHash("old-hash");
        u.setTokenVersion(2);

        when(users.findById(uid)).thenReturn(Optional.of(u));
        when(encoder.matches("oldPass123", "old-hash")).thenAnswer(inv -> {
            assertThat(inTx.get()).isFalse();
            return true;
        });
        when(encoder.matches("newPass456", "old-hash")).thenAnswer(inv -> {
            assertThat(inTx.get()).isFalse();
            return false;
        });
        when(encoder.encode("newPass456")).thenAnswer(inv -> {
            assertThat(inTx.get()).isFalse();
            return "new-hash";
        });
        when(jdbc.queryForList(contains("token_version = coalesce(token_version, 0) + 1"),
                eq("new-hash"), eq(uid), eq("old-hash")))
                .thenReturn(List.of(Map.of("tokenVersion", 3, "username", "student", "role", "user")));

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification, null, tx);
        ResponseEntity<?> resp = controller.changePassword(uid, new AuthController.ChangePasswordReq("oldPass123", "newPass456"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        assertThat(body.get("ok")).isEqualTo(true);

        // 签发的新令牌版本应为数据库原子递增后返回的 3
        JwtService.TokenInfo parsed = jwt.parse(String.valueOf(body.get("token")));
        assertThat(parsed).isNotNull();
        assertThat(parsed.version()).isEqualTo(3);

        // 托管实体未被修改，且带原哈希与未停用防线，同时作废旧重置令牌
        assertThat(u.getPasswordHash()).isEqualTo("old-hash");
        assertThat(u.getTokenVersion()).isEqualTo(2);
        verify(users, never()).save(any());
        verify(jdbc).update(contains("update password_reset_token set used_at = now()"), eq(uid));

        // 并发改密/封禁导致原 password_hash 不匹配（返回空行）-> 409 且不签发新 Token
        when(jdbc.queryForList(contains("token_version = coalesce(token_version, 0) + 1"),
                eq("new-hash"), eq(uid), eq("old-hash")))
                .thenReturn(List.of());
        ResponseEntity<?> conflictResp = controller.changePassword(uid, new AuthController.ChangePasswordReq("oldPass123", "newPass456"));
        assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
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
                    String ttlArg = String.valueOf((Object) inv.getArgument(2));
                    assertThat(ttlArg).isEqualTo("900");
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
        when(otherIpReq.getRemoteAddr()).thenReturn("127.0.0.1");
        when(otherIpReq.getHeader("X-Real-IP")).thenReturn("203.0.113.99");
        assertThat(controller.login(new AuthController.LoginReq("alice", "goodPass"), otherIpReq).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void registerAllowsUnverifiedDuplicateEmailButBlocksVerifiedEmailAndDuplicateUsername() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
        when(req.getHeader("X-Real-IP")).thenReturn("198.51.100.20");
        when(encoder.encode(anyString())).thenReturn("hashed-pw");

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification);

        // 1. 用户名已存在 -> 409
        when(users.existsByUsernameIgnoreCase("taken_user")).thenReturn(true);
        assertThat(controller.register(new AuthController.RegisterReq("taken_user", "secret123", null), req).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // 2. 已验证邮箱被占用 -> 409
        when(users.existsByUsernameIgnoreCase("new_user")).thenReturn(false);
        when(users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue("verified@example.com"))
                .thenReturn(Optional.of(new User()));
        assertThat(controller.register(new AuthController.RegisterReq("new_user", "secret123", "Verified@Example.com"), req).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // 3. 未验证邮箱允许注册（防止他人未验证抢占真实持有人邮箱），且触发发送验证信
        when(users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue("shared@example.com"))
                .thenReturn(Optional.empty());
        when(verification.send(any(UUID.class), eq("shared@example.com"), eq("new_user"))).thenReturn(true);

        ResponseEntity<?> okResp = controller.register(
                new AuthController.RegisterReq("new_user", "secret123", "  Shared@Example.com "), req);
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = (Map<String, Object>) okResp.getBody();
        assertThat(body.get("username")).isEqualTo("new_user");
        assertThat(body.get("emailVerificationSent")).isEqualTo(true);
        assertThat(jwt.parse(String.valueOf(body.get("token")))).isNotNull();
    }

    @Test
    void registerHandlesConcurrentUniqueConstraintAndOversizedPassword() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(encoder.encode(anyString())).thenReturn("hashed");

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification);

        // 超出 BCrypt 72 UTF-8 字节上限（如 30 个三字节汉字 = 90 字节）-> 400
        String tooLongUtf8 = "中".repeat(30);
        assertThat(controller.register(new AuthController.RegisterReq("u_long", tooLongUtf8, null), req).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // save 并发冲突抛 DataIntegrityViolationException -> 409
        when(users.existsByUsernameIgnoreCase("race_user")).thenReturn(false);
        when(users.save(any(User.class))).thenThrow(new org.springframework.dao.DataIntegrityViolationException("dup"));
        assertThat(controller.register(new AuthController.RegisterReq("race_user", "secret123", null), req).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void bindEmailStagesPendingEmailUnbindsOnBlankAndRejectsWrongPasswordOrTakenVerifiedEmail() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        when(encoder.encode(anyString())).thenReturn("dummy");

        UUID uid = UUID.randomUUID();
        User u = new User();
        u.setId(uid);
        u.setUsername("bob");
        u.setPasswordHash("bob-hash");
        u.setEmail("old@example.com");
        u.setEmailVerified(true);

        when(users.findById(uid)).thenReturn(Optional.of(u));
        when(encoder.matches("wrongPw", "bob-hash")).thenReturn(false);
        when(encoder.matches("rightPw", "bob-hash")).thenReturn(true);

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification);

        // 1. 当前密码错误 -> 403
        assertThat(controller.bindEmail(uid, new AuthController.BindEmailReq("wrongPw", "new@example.com")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // 2. 他人已验证邮箱 -> 409
        User other = new User();
        other.setId(UUID.randomUUID());
        when(users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue("taken@example.com")).thenReturn(Optional.of(other));
        assertThat(controller.bindEmail(uid, new AuthController.BindEmailReq("rightPw", "taken@example.com")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // 3. 换绑新邮箱：定向更新 pending_email，保留原已验证 email，作废旧重置令牌并发送验证信
        when(users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue("next@example.com")).thenReturn(Optional.empty());
        when(jdbc.update(argThat((String s) -> s != null && s.contains("set pending_email = ?")
                        && s.contains("password_hash = ?") && s.contains("not coalesce(disabled, false)")),
                eq("next@example.com"), eq(uid), eq("bob-hash")))
                .thenReturn(1);
        when(verification.send(uid, "next@example.com", "bob")).thenReturn(true);
        ResponseEntity<?> stageResp = controller.bindEmail(uid, new AuthController.BindEmailReq("rightPw", " Next@Example.com "));
        assertThat(stageResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> stageBody = (Map<String, Object>) stageResp.getBody();
        assertThat(stageBody.get("email")).isEqualTo("old@example.com");
        assertThat(stageBody.get("pendingEmail")).isEqualTo("next@example.com");
        assertThat(stageBody.get("mailSent")).isEqualTo(true);
        verify(jdbc, times(1)).update(contains("update password_reset_token set used_at = now()"), eq(uid));

        // 4. 传空字符串解绑邮箱：定向 SQL 清空列（绝不调用 users.save 全列覆写），并作废旧验证令牌与重置令牌
        when(jdbc.update(argThat((String s) -> s != null && s.contains("set email = null")
                        && s.contains("password_hash = ?") && s.contains("not coalesce(disabled, false)")),
                eq(uid), eq("bob-hash")))
                .thenReturn(1);
        ResponseEntity<?> unbindResp = controller.bindEmail(uid, new AuthController.BindEmailReq("rightPw", "   "));
        assertThat(unbindResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> unbindBody = (Map<String, Object>) unbindResp.getBody();
        assertThat(unbindBody.get("email")).isEqualTo("");
        assertThat(unbindBody.get("emailVerified")).isEqualTo(false);
        verify(users, never()).save(any());
        verify(verification).invalidate(uid);
        verify(jdbc, times(2)).update(contains("update password_reset_token set used_at = now()"), eq(uid));

        // 5. BCrypt 校验窗口内管理员停用/改密导致条件更新返回 0 行 -> 409 拒绝且不发邮件
        when(jdbc.update(argThat((String s) -> s != null && s.contains("set pending_email = ?")),
                eq("race@example.com"), eq(uid), eq("bob-hash")))
                .thenReturn(0);
        ResponseEntity<?> raceResp = controller.bindEmail(uid, new AuthController.BindEmailReq("rightPw", "race@example.com"));
        assertThat(raceResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verify(verification, never()).send(eq(uid), eq("race@example.com"), anyString());
    }

    @Test
    void registerEnforcesPerIpHourlyRateLimitAndLocalLoginFallbackPreservesLockedKeys() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        when(encoder.encode(anyString())).thenReturn("hashed");
        when(users.existsByUsernameIgnoreCase(anyString())).thenReturn(false);

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification, null, null, 3);
        HttpServletRequest regReq = mock(HttpServletRequest.class);
        when(regReq.getRemoteAddr()).thenReturn("127.0.0.1");
        when(regReq.getHeader("X-Real-IP")).thenReturn("198.51.100.50");

        for (int i = 0; i < 10; i++) {
            assertThat(controller.register(new AuthController.RegisterReq("u_reg_" + i, "secret123", null), regReq)
                    .getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<?> regBlocked = controller.register(
                new AuthController.RegisterReq("u_reg_over", "secret123", null), regReq);
        assertThat(regBlocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // 本地登录防爆破降级表超容量（maxKeys=3）时，已锁定目标不会被随机用户名噪音清零
        User alice = new User();
        alice.setId(UUID.randomUUID());
        alice.setUsername("alice");
        alice.setRole("user");
        alice.setPasswordHash("alice-hash");
        when(users.findByUsernameIgnoreCase("alice")).thenReturn(Optional.of(alice));
        when(encoder.matches("bad", "alice-hash")).thenReturn(false);
        when(encoder.matches("good", "alice-hash")).thenReturn(true);

        HttpServletRequest loginReq = mock(HttpServletRequest.class);
        when(loginReq.getRemoteAddr()).thenReturn("127.0.0.1");
        when(loginReq.getHeader("X-Real-IP")).thenReturn("203.0.113.20");
        for (int i = 0; i < 5; i++) {
            assertThat(controller.login(new AuthController.LoginReq("alice", "bad"), loginReq).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(controller.login(new AuthController.LoginReq("alice", "good"), loginReq).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        for (int i = 0; i < 10; i++) {
            assertThat(controller.login(new AuthController.LoginReq("ghost_" + i, "bad"), loginReq).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(controller.login(new AuthController.LoginReq("alice", "good"), loginReq).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void loginRejectsDisabledUserWith403OnlyAfterMatchingBcrypt() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("10.0.0.9");
        when(encoder.encode(anyString())).thenReturn("dummy");

        User banned = new User();
        banned.setId(UUID.randomUUID());
        banned.setUsername("banned_stu");
        banned.setPasswordHash("banned-hash");
        banned.setRole("user");
        banned.setDisabled(true);

        when(users.findByUsernameIgnoreCase("banned_stu")).thenReturn(Optional.of(banned));
        when(encoder.matches("wrongPw", "banned-hash")).thenReturn(false);
        when(encoder.matches("correctPw", "banned-hash")).thenReturn(true);

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification, null);

        // 密码错误时仍统一返回 401，不暴露该账号已被封禁
        assertThat(controller.login(new AuthController.LoginReq("banned_stu", "wrongPw"), req).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // 密码正确时在 BCrypt 校验后返回 403 明确提示停用且不签发 Token
        ResponseEntity<?> forbidden = controller.login(new AuthController.LoginReq("banned_stu", "correctPw"), req);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(forbidden.getBody())).contains("停用");
    }

    @Test
    void bindEmailAndChangePasswordEnforceOriginalPasswordFailureLockout() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwt = new JwtService("0123456789abcdef0123456789abcdef", 3600);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);

        UUID uid = UUID.randomUUID();
        User u = new User();
        u.setId(uid);
        u.setUsername("carol");
        u.setRole("user");
        u.setPasswordHash("carol-hash");
        when(users.findById(uid)).thenReturn(Optional.of(u));
        when(encoder.matches("wrong", "carol-hash")).thenReturn(false);
        when(encoder.matches("right", "carol-hash")).thenReturn(true);

        AuthController controller = new AuthController(users, encoder, jwt, jdbc, verification);

        for (int i = 0; i < 5; i++) {
            assertThat(controller.bindEmail(uid, new AuthController.BindEmailReq("wrong", "a@b.com")).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }

        // 连续 5 次原密码错误后锁定 15 分钟：换绑邮箱与修改密码即使传正确密码也返回 429
        assertThat(controller.bindEmail(uid, new AuthController.BindEmailReq("right", "a@b.com")).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(controller.changePassword(uid, new AuthController.ChangePasswordReq("right", "newPass123")).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }
}
