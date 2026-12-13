package com.quiz.auth;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 邮箱验证服务单元测试：验证 60 秒发送冷却、正常消费令牌、已占用邮箱拦截与邮箱变更后旧链接失效。
 */
class EmailVerificationServiceTest {

    @Test
    void sendRespects60SecondCooldown() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MailService mail = mock(MailService.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(contains("from email_verification_token"), eq(Integer.class), eq(uid)))
                .thenReturn(1);

        EmailVerificationService service = new EmailVerificationService(jdbc, mail);
        boolean sent = service.send(uid, "user@example.com", "alice");

        assertThat(sent).isFalse();
        verify(mail, never()).sendVerificationLink(anyString(), anyString(), anyString());
    }

    @Test
    void verifyActivatesEmailAndRejectsTakenOrChangedEmail() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MailService mail = mock(MailService.class);
        UUID uid = UUID.randomUUID();

        // 1) 正常验证通过
        when(jdbc.queryForList(contains("update email_verification_token"), anyString()))
                .thenReturn(List.of(Map.of("profile_id", uid.toString(), "email", "alice@example.com")));
        when(jdbc.queryForObject(contains("email_verified and id <> ?"), eq(Integer.class), eq("alice@example.com"), eq(uid)))
                .thenReturn(0);
        when(jdbc.update(contains("update profiles"), eq("alice@example.com"), eq(uid), eq("alice@example.com"), eq("alice@example.com")))
                .thenReturn(1);

        EmailVerificationService service = new EmailVerificationService(jdbc, mail);
        assertThat(service.verify("raw-token-ok")).isEqualTo("alice@example.com");
        verify(jdbc).queryForList(contains("not coalesce(p.disabled, false)"), anyString());
        verify(jdbc).update(contains("and not coalesce(disabled, false)"),
                eq("alice@example.com"), eq(uid), eq("alice@example.com"), eq("alice@example.com"));
        // 邮箱验证通过后应清理其他账号上尚未验证的同名历史残留邮箱/待验证邮箱
        verify(jdbc).update(contains("where id <> ?"),
                eq("alice@example.com"), eq("alice@example.com"), eq(uid), eq("alice@example.com"), eq("alice@example.com"));

        // 2) 已被其他已验证账号占用 -> 拒绝
        when(jdbc.queryForObject(contains("email_verified and id <> ?"), eq(Integer.class), eq("alice@example.com"), eq(uid)))
                .thenReturn(1);
        assertThatThrownBy(() -> service.verify("raw-token-taken"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已被其他账号使用");

        // 3) 用户已解绑/修改邮箱 -> updated=0 拒绝
        when(jdbc.queryForObject(contains("email_verified and id <> ?"), eq(Integer.class), eq("alice@example.com"), eq(uid)))
                .thenReturn(0);
        when(jdbc.update(contains("update profiles"), eq("alice@example.com"), eq(uid), eq("alice@example.com"), eq("alice@example.com")))
                .thenReturn(0);
        assertThatThrownBy(() -> service.verify("raw-token-stale"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已失效");
    }

    @Test
    void sendAcquiresAdvisoryLockDispatchesAsyncAndReleasesCooldownWhenSmtpFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MailService mail = mock(MailService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        UUID uid = UUID.randomUUID();
        when(mail.enabled()).thenReturn(true);
        when(jdbc.queryForObject(contains("from email_verification_token"), eq(Integer.class), eq(uid)))
                .thenReturn(0);
        // 模拟 SMTP 发送失败返回 false
        when(mail.sendVerificationLink(eq("alice@example.com"), eq("alice"), anyString()))
                .thenReturn(false);

        final Runnable[] asyncTask = new Runnable[1];
        EmailVerificationService service = new EmailVerificationService(jdbc, mail, tx, task -> asyncTask[0] = task);

        boolean accepted = service.send(uid, "alice@example.com", "alice");
        assertThat(accepted).isTrue();
        // 主线程仅提交任务，不同步阻塞在 SMTP
        verify(jdbc).queryForList(contains("pg_advisory_xact_lock"), eq(uid.toString()));
        verify(mail, never()).sendVerificationLink(anyString(), anyString(), anyString());
        assertThat(asyncTask[0]).isNotNull();

        // 异步执行发送失败后，必须作废令牌并将 created_at 回拨以缩短冷却锁
        asyncTask[0].run();
        verify(mail, times(1)).sendVerificationLink(eq("alice@example.com"), eq("alice"), anyString());
        verify(jdbc).update(contains("created_at = now() - interval '50 seconds'"), anyString());
    }

    @Test
    void sendEnforcesTargetEmailCooldownAndDailyCapAcrossDifferentProfilesWithOrderedLocks() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MailService mail = mock(MailService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(mail.enabled()).thenReturn(true);

        UUID otherUid = UUID.randomUUID();
        when(jdbc.queryForObject(contains("where profile_id = ?"), eq(Integer.class), eq(otherUid))).thenReturn(0);
        // 1) 同目标邮箱（忽略大小写）60 秒内已被其他账号发送 -> 拒绝且不落库不发信
        when(jdbc.queryForObject(contains("lower(email) = ? and created_at > now() - interval '60 seconds'"),
                eq(Integer.class), eq("victim@example.com"))).thenReturn(1);

        EmailVerificationService service = new EmailVerificationService(jdbc, mail, tx, Runnable::run);
        assertThat(service.send(otherUid, "  Victim@Example.COM ", "attacker")).isFalse();
        verify(mail, never()).sendVerificationLink(anyString(), anyString(), anyString());

        // 验证两把 advisory lock 按固定字典序（email_target < email_verify）获取防死锁
        var lockOrder = inOrder(jdbc);
        lockOrder.verify(jdbc).queryForList(contains("email_target:"), eq("victim@example.com"));
        lockOrder.verify(jdbc).queryForList(contains("email_verify:"), eq(otherUid.toString()));

        // 2) 同目标邮箱 24 小时已发满 5 次 -> 拒绝
        when(jdbc.queryForObject(contains("lower(email) = ? and created_at > now() - interval '60 seconds'"),
                eq(Integer.class), eq("victim@example.com"))).thenReturn(0);
        when(jdbc.queryForObject(contains("lower(email) = ? and created_at > now() - interval '24 hours'"),
                eq(Integer.class), eq("victim@example.com"))).thenReturn(5);
        assertThat(service.send(otherUid, "victim@example.com", "attacker2")).isFalse();
        verify(jdbc, never()).update(contains("insert into email_verification_token"), any(), any(), any());
    }
}
