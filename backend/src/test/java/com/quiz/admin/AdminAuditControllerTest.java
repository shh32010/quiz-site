package com.quiz.admin;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 后台操作审计控制器单元测试：验证多维筛选（action/targetType/#targetId）与分页防溢出。
 */
class AdminAuditControllerTest {

    @Test
    void listFiltersByActionTargetTypeNormalizedTargetIdAndClampsPage() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("from admin_audit_log l"), eq(Integer.class), any(Object[].class)))
                .thenReturn(1);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        when(jdbc.queryForList(sqlCaptor.capture(), argsCaptor.capture()))
                .thenReturn(List.of(Map.of("id", 10L, "action", "question.update")));

        AdminAuditController controller = new AdminAuditController(jdbc);
        Map<String, Object> res = controller.list("question.update", "question", "#354502", 999_999_999, 500);

        assertThat(res.get("total")).isEqualTo(1);
        assertThat(res.get("page")).isEqualTo(AdminQueryUtils.MAX_PAGE);
        assertThat(res.get("size")).isEqualTo(100);

        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("l.action = ?");
        assertThat(sql).contains("l.target_type = ?");
        assertThat(sql).contains("l.target_id = ?");

        Object[] args = argsCaptor.getValue();
        assertThat(args[0]).isEqualTo("question.update");
        assertThat(args[1]).isEqualTo("question");
        assertThat(args[2]).isEqualTo("354502");
        assertThat(args[3]).isEqualTo(100);
        assertThat(args[4]).isEqualTo((AdminQueryUtils.MAX_PAGE - 1) * 100);
    }

    @Test
    void listTreatsAllAndBlankFiltersAsWildcard() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("from admin_audit_log l"), eq(Integer.class), any(Object[].class)))
                .thenReturn(0);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), any(Object[].class)))
                .thenReturn(List.of());

        AdminAuditController controller = new AdminAuditController(jdbc);
        Map<String, Object> res = controller.list("all", "all", "  ", -5, 0);

        assertThat(res.get("page")).isEqualTo(1);
        assertThat(res.get("size")).isEqualTo(1);
        String sql = sqlCaptor.getValue();
        assertThat(sql).doesNotContain("l.action = ?");
        assertThat(sql).doesNotContain("l.target_type = ?");
        assertThat(sql).doesNotContain("l.target_id = ?");
    }
}
