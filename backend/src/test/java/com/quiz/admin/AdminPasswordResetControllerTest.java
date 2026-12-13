package com.quiz.admin;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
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
 * 管理员密码重置控制器单元测试：验证禁止重置管理员、作废旧重置令牌与事务一致性。
 */
class AdminPasswordResetControllerTest {

    private static TransactionTemplate syncTx() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        return tx;
    }

    @Test
    void forbidsResettingAdminAccount() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UUID adminId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("rootadmin")))
                .thenReturn(List.of(Map.of("id", targetId, "username", "rootadmin", "role", "admin")));

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, syncTx());
        assertThatThrownBy(() -> controller.reset(adminId, new AdminPasswordResetController.ResetReq("rootadmin")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理员");
        verify(jdbc, never()).update(contains("update profiles set password_hash"), any(), any());
    }

    @Test
    void resetsUserPasswordAndInvalidatesResetTokens() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UUID adminId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("student1")))
                .thenReturn(List.of(Map.of("id", targetId, "username", "student1", "role", "user")));
        when(jdbc.update(contains("update profiles set password_hash"), eq("hashed-temp"), eq(targetId)))
                .thenReturn(1);
        when(encoder.encode(anyString())).thenReturn("hashed-temp");

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, syncTx());
        Map<String, Object> res = controller.reset(adminId, new AdminPasswordResetController.ResetReq("student1"));

        assertThat(res.get("ok")).isEqualTo(true);
        assertThat(res.get("username")).isEqualTo("student1");
        assertThat(String.valueOf(res.get("password"))).hasSize(16);
        verify(jdbc).update(contains("update profiles set password_hash"), eq("hashed-temp"), eq(targetId));
        verify(jdbc).update(contains("update password_reset_token set used_at = now()"), eq(targetId));
        // 按用户名直接重置时，同步关闭该用户关联的未结工单
        verify(jdbc).update(contains("update password_reset_request"), eq("student1"));
    }

    @Test
    void resetRequestClaimsTicketAtomicallyAndDoesNotMarkRejectedOnDatabaseError() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UUID adminId = UUID.randomUUID();

        // 1) 已被其他管理员抢先处理的工单 -> 原子 UPDATE 返回空列表，直接报已处理且不标 rejected
        when(jdbc.queryForList(contains("where id = ? and status = 'open'"), eq(10L)))
                .thenReturn(List.of());

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, syncTx());
        assertThatThrownBy(() -> controller.resetRequest(adminId, 10L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已处理");
        verify(jdbc, never()).update(contains("set status = 'rejected'"), any(), anyLong());

        // 2) 数据库瞬时超时异常 -> 事务回滚保持 open，绝不误标为 rejected 也不把 SQL 异常写入 admin_note
        when(jdbc.queryForList(contains("where id = ? and status = 'open'"), eq(11L)))
                .thenReturn(List.of(Map.of("username", "student2")));
        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("student2")))
                .thenThrow(new QueryTimeoutException("canceling statement due to lock timeout"));

        assertThatThrownBy(() -> controller.resetRequest(adminId, 11L))
                .isInstanceOf(QueryTimeoutException.class);
        verify(jdbc, never()).update(contains("set status = 'rejected'"), any(), anyLong());

        // 3) 目标账号不存在（真实业务非法） -> 标为 rejected
        reset(jdbc);
        when(jdbc.queryForList(contains("where id = ? and status = 'open'"), eq(12L)))
                .thenReturn(List.of(Map.of("username", "ghost_user")));
        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("ghost_user")))
                .thenReturn(List.of());

        assertThatThrownBy(() -> controller.resetRequest(adminId, 12L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("用户不存在");
        verify(jdbc).update(contains("set status = 'rejected'"), eq("用户不存在"), eq(12L));
    }

    @Test
    void rejectMarksOpenTicketAsRejectedAndWritesAuditLog() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForList(contains("where id = ? and status = 'open'"), eq("联系方式无效"), eq(25L)))
                .thenReturn(List.of(Map.of("username", "spammer")));

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, syncTx(), audit);
        Map<String, Object> res = controller.reject(adminId, 25L, new AdminPasswordResetController.RejectReq("联系方式无效"));

        assertThat(res.get("ok")).isEqualTo(true);
        verify(jdbc).update(contains("insert into admin_audit_log"),
                eq(adminId), eq("pwd.reject"), eq("reset_request"), eq("25"), anyString(), any(), any());
    }

    @Test
    void auditFailureFailsClosedInsideTransactionAndAutoRejectWritesAuditLog() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        TransactionTemplate tx = syncTx();
        AdminAuditService audit = mock(AdminAuditService.class);
        UUID adminId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        // 1) reset 与 resetRequest 的审计必须落在 tx.execute 内部，且审计失败时直接抛出回滚
        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("student1")))
                .thenReturn(List.of(Map.of("id", targetId, "username", "student1", "role", "user")));
        when(jdbc.update(contains("update profiles set password_hash"), eq("hashed-temp"), eq(targetId)))
                .thenReturn(1);
        when(encoder.encode(anyString())).thenReturn("hashed-temp");
        doThrow(new DataAccessResourceFailureException("audit table down"))
                .when(audit).record(eq(adminId), eq("pwd.reset"), eq("user"), eq(targetId.toString()), anyString(), isNull(), isNull());

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, tx, audit);
        assertThatThrownBy(() -> controller.reset(adminId, new AdminPasswordResetController.ResetReq("student1")))
                .isInstanceOf(DataAccessResourceFailureException.class);
        InOrder inOrder = inOrder(tx, audit);
        inOrder.verify(tx).execute(any());
        inOrder.verify(audit).record(eq(adminId), eq("pwd.reset"), eq("user"), eq(targetId.toString()), anyString(), isNull(), isNull());

        // 2) 工单目标不存在自动驳回时，应写入 pwd.reject 审计留痕
        reset(jdbc, audit);
        when(jdbc.queryForList(contains("where id = ? and status = 'open'"), eq(30L)))
                .thenReturn(List.of(Map.of("username", "missing_user")));
        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("missing_user")))
                .thenReturn(List.of());
        when(jdbc.update(contains("set status = 'rejected'"), eq("用户不存在"), eq(30L))).thenReturn(1);

        assertThatThrownBy(() -> controller.resetRequest(adminId, 30L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("用户不存在");
        verify(audit).record(eq(adminId), eq("pwd.reject"), eq("reset_request"), eq("30"), anyString(), isNull(), any());
    }

    @Test
    void resetForGuardsNonAdminInSqlAndRejectsZeroRowUpdate() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UUID adminId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where lower(username)"), eq("race_admin")))
                .thenReturn(List.of(Map.of("id", targetId, "username", "race_admin", "role", "user")));
        when(encoder.encode(anyString())).thenReturn("hashed-temp");
        when(jdbc.update(contains("coalesce(role, 'user') <> 'admin'"), eq("hashed-temp"), eq(targetId)))
                .thenReturn(0);

        AdminPasswordResetController controller = new AdminPasswordResetController(jdbc, encoder, syncTx());
        assertThatThrownBy(() -> controller.reset(adminId, new AdminPasswordResetController.ResetReq("race_admin")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理员");
    }
}
