package com.quiz.auth;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 找回密码控制器单元测试：验证同账号 60 秒冷却防邮件轰炸与异步发信流程。
 */
class PasswordResetControllerTest {

    private static User verifiedUser(String username, String email) {
        User u = new User();
        u.setId(UUID.randomUUID());
        u.setUsername(username);
        u.setEmail(email);
        u.setEmailVerified(true);
        return u;
    }

    @Test
    void forgotSkipsSendingWhenWithinCooldownWindow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        MailService mail = mock(MailService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);

        User u = verifiedUser("alice", "alice@example.com");
        when(users.findByEmailIgnoreCase("alice@example.com")).thenReturn(List.of(u));
        when(jdbc.queryForObject(contains("from password_reset_token"), eq(Integer.class), eq(u.getId())))
                .thenReturn(1);

        // 注入同步 Executor 便于断言异步任务是否执行
        PasswordResetController controller = new PasswordResetController(jdbc, users, mail, encoder, Runnable::run);
        Map<String, Object> res = controller.forgot(new PasswordResetController.ForgotReq("alice@example.com"));

        assertThat(res.get("ok")).isEqualTo(true);
        verify(mail, never()).sendResetLink(anyString(), anyString(), anyString());
        verify(jdbc, never()).update(contains("insert into password_reset_token"), any(), any());
    }

    @Test
    void forgotDispatchesMailSendingViaAsyncExecutor() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        MailService mail = mock(MailService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);

        User u = verifiedUser("bob", "bob@example.com");
        when(users.findByEmailIgnoreCase("bob@example.com")).thenReturn(List.of(u));
        when(jdbc.queryForObject(contains("from password_reset_token"), eq(Integer.class), eq(u.getId())))
                .thenReturn(0);
        when(mail.enabled()).thenReturn(true);
        when(mail.sendResetLink(eq("bob@example.com"), eq("bob"), anyString())).thenReturn(true);

        // 捕获提交给异步执行器的任务，验证主请求返回前不阻塞在 SMTP 上
        final Runnable[] capturedTask = new Runnable[1];
        PasswordResetController controller = new PasswordResetController(jdbc, users, mail, encoder, task -> capturedTask[0] = task);
        Map<String, Object> res = controller.forgot(new PasswordResetController.ForgotReq("bob@example.com"));

        assertThat(res.get("ok")).isEqualTo(true);
        verify(mail, never()).sendResetLink(anyString(), anyString(), anyString());
        assertThat(capturedTask[0]).isNotNull();

        capturedTask[0].run();
        verify(mail, times(1)).sendResetLink(eq("bob@example.com"), eq("bob"), anyString());
    }

    @Test
    void forgotDoesNotCreateAdminTicketForUnverifiedEmail() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        MailService mail = mock(MailService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);

        User unverified = new User();
        unverified.setId(UUID.randomUUID());
        unverified.setUsername("unverified_user");
        unverified.setEmail("u@example.com");
        unverified.setEmailVerified(false);
        when(users.findByEmailIgnoreCase("u@example.com")).thenReturn(List.of(unverified));

        PasswordResetController controller = new PasswordResetController(jdbc, users, mail, encoder, Runnable::run);
        Map<String, Object> res = controller.forgot(new PasswordResetController.ForgotReq("u@example.com"));

        assertThat(res.get("ok")).isEqualTo(true);
        // 未验证邮箱不得自动刷入后台工单表
        verify(jdbc, never()).update(contains("insert into password_reset_request"), any(), any(), any());
    }

    @Test
    void forgotReleasesCooldownAndFallsBackToIdempotentAdminTicketWhenSmtpFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        MailService mail = mock(MailService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);

        User u = verifiedUser("carol", "carol@example.com");
        when(users.findByEmailIgnoreCase("carol@example.com")).thenReturn(List.of(u));
        when(jdbc.queryForObject(contains("from password_reset_token"), eq(Integer.class), eq(u.getId())))
                .thenReturn(0);
        when(mail.enabled()).thenReturn(true);
        when(mail.sendResetLink(eq("carol@example.com"), eq("carol"), anyString())).thenReturn(false);

        PasswordResetController controller = new PasswordResetController(jdbc, users, mail, encoder, Runnable::run);
        controller.forgot(new PasswordResetController.ForgotReq("carol@example.com"));

        verify(jdbc).queryForList(contains("pg_advisory_xact_lock"), eq(u.getId().toString()));
        verify(jdbc).update(contains("created_at = now() - interval '50 seconds'"), anyString());
        verify(jdbc).update(contains("on conflict (lower(username)) where status = 'open' do nothing"),
                eq("carol"), eq("carol@example.com"), anyString());
    }

    @Test
    void resetConsumesValidTokenIncrementsVersionAndRejectsInvalidOrTooLongPassword() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        MailService mail = mock(MailService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);

        UUID uid = UUID.randomUUID();
        when(jdbc.queryForList(contains("update password_reset_token"), anyString()))
                .thenReturn(List.of(Map.of("profile_id", uid)));
        when(encoder.encode("newPass123")).thenReturn("hashed-new");

        PasswordResetController controller = new PasswordResetController(jdbc, users, mail, encoder, Runnable::run);
        ResponseEntity<?> ok = controller.reset(new PasswordResetController.ResetReq("valid-token", "newPass123"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(jdbc).update(contains("token_version = coalesce(token_version, 0) + 1"), eq("hashed-new"), eq(uid));
        verify(jdbc).update(contains("update password_reset_request"), eq(uid));

        // 停用账号或无效/过期令牌 -> 400 且绝不更新密码
        reset(jdbc);
        when(jdbc.queryForList(contains("update password_reset_token"), anyString()))
                .thenReturn(List.of());
        ResponseEntity<?> invalid = controller.reset(new PasswordResetController.ResetReq("disabled-or-expired", "newPass123"));
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(jdbc, never()).update(contains("update profiles set password_hash"), any(), any());

        // 超长密码（超出 BCrypt 72 字节约束）拦截返回 400
        ResponseEntity<?> tooLong = controller.reset(new PasswordResetController.ResetReq("valid-token", "a".repeat(73)));
        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
