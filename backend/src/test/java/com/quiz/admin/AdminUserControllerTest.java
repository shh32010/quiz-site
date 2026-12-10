package com.quiz.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 管理后台用户管控单元测试：
 * 验证仅允许 user <-> unlimited 互转、禁止对管理员账号改权/封禁/踢下线、封禁同步递增 token_version 秒级掉线并记录审计。
 */
class AdminUserControllerTest {

    @Test
    void forbidsMutatingAdminRoleStatusOrSession() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();
        UUID otherAdminId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where id = ?"), eq(otherAdminId)))
                .thenReturn(List.of(Map.of("id", otherAdminId, "username", "root2", "role", "admin", "disabled", false)));

        AdminUserController controller = new AdminUserController(jdbc, audit);

        assertThatThrownBy(() -> controller.updateRole(adminId, otherAdminId, new AdminUserController.RoleReq("user")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理员");

        assertThatThrownBy(() -> controller.updateStatus(adminId, otherAdminId, new AdminUserController.StatusReq(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理员");

        assertThatThrownBy(() -> controller.kick(adminId, otherAdminId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("管理员");

        // 也严禁把普通用户提权为 admin
        UUID studentId = UUID.randomUUID();
        when(jdbc.queryForList(contains("from profiles where id = ?"), eq(studentId)))
                .thenReturn(List.of(Map.of("id", studentId, "username", "stu1", "role", "user", "disabled", false)));
        assertThatThrownBy(() -> controller.updateRole(adminId, studentId, new AdminUserController.RoleReq("admin")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅支持");
    }

    @Test
    void togglesUnlimitedRoleDisablesWithTokenBumpAndWritesAuditLog() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();
        UUID studentId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where id = ?"), eq(studentId)))
                .thenReturn(List.of(Map.of("id", studentId, "username", "alice", "role", "user", "disabled", false)));
        when(jdbc.update(eq("update profiles set role = ? where id = ? and role <> 'admin'"), eq("unlimited"), eq(studentId)))
                .thenReturn(1);
        when(jdbc.update(contains("set disabled = true, token_version = coalesce(token_version, 0) + 1"), eq(studentId)))
                .thenReturn(1);
        when(jdbc.update(contains("set disabled = false"), eq(studentId)))
                .thenReturn(1);
        when(jdbc.update(contains("set token_version = coalesce(token_version, 0) + 1"), eq(studentId)))
                .thenReturn(1);

        AdminUserController controller = new AdminUserController(jdbc, audit);

        // 1. 切换为免限角色 unlimited
        Map<String, Object> roleRes = controller.updateRole(adminId, studentId, new AdminUserController.RoleReq("unlimited"));
        assertThat(roleRes.get("role")).isEqualTo("unlimited");
        verify(jdbc).update(eq("update profiles set role = ? where id = ? and role <> 'admin'"), eq("unlimited"), eq(studentId));
        verify(jdbc).update(contains("insert into admin_audit_log"), eq(adminId), eq("user.role"), eq("user"), eq(studentId.toString()), anyString(), any(), any());

        // 2. 禁用账号时同步递增 token_version 秒级踢下线并作废一次性重置/验证令牌
        Map<String, Object> statusRes = controller.updateStatus(adminId, studentId, new AdminUserController.StatusReq(true));
        assertThat(statusRes.get("disabled")).isEqualTo(true);
        verify(jdbc).update(contains("set disabled = true, token_version = coalesce(token_version, 0) + 1"), eq(studentId));
        verify(jdbc).update(contains("update password_reset_token set used_at = now()"), eq(studentId));
        verify(jdbc).update(contains("update email_verification_token set used_at = now()"), eq(studentId));
        verify(jdbc).update(contains("insert into admin_audit_log"), eq(adminId), eq("user.disable"), eq("user"), eq(studentId.toString()), anyString(), any(), any());

        // 3. 解封账号与单独强制踢下线均写入对应审计
        Map<String, Object> enableRes = controller.updateStatus(adminId, studentId, new AdminUserController.StatusReq(false));
        assertThat(enableRes.get("disabled")).isEqualTo(false);
        verify(jdbc).update(contains("insert into admin_audit_log"), eq(adminId), eq("user.enable"), eq("user"), eq(studentId.toString()), anyString(), any(), any());

        Map<String, Object> kickRes = controller.kick(adminId, studentId);
        assertThat(kickRes.get("ok")).isEqualTo(true);
        verify(jdbc).update(contains("insert into admin_audit_log"), eq(adminId), eq("user.kick"), eq("user"), eq(studentId.toString()), anyString(), any(), any());
    }

    @Test
    void abortsAndSkipsAuditWhenConcurrentAdminPromotionCausesZeroRowsUpdated() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();
        UUID studentId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from profiles where id = ?"), eq(studentId)))
                .thenReturn(List.of(Map.of("id", studentId, "username", "alice", "role", "user", "disabled", false)));
        // 模拟读取后目标账号并发被提权为 admin，导致条件更新返回 0 行
        when(jdbc.update(anyString(), any(), any())).thenReturn(0);
        when(jdbc.update(anyString(), eq(studentId))).thenReturn(0);

        AdminUserController controller = new AdminUserController(jdbc, audit);

        assertThatThrownBy(() -> controller.updateRole(adminId, studentId, new AdminUserController.RoleReq("unlimited")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未生效");
        assertThatThrownBy(() -> controller.updateStatus(adminId, studentId, new AdminUserController.StatusReq(true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未生效");
        assertThatThrownBy(() -> controller.kick(adminId, studentId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未生效");

        verify(jdbc, never()).update(contains("insert into admin_audit_log"), any(), anyString(), anyString(), anyString(), anyString(), any(), any());
    }
}
