package com.quiz.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 反馈工作台与高错率巡检控制器单元测试：
 * 验证状态/类型筛选、同题报错一键合并结单与近 N 天高错率巡检 SQL 口径。
 */
class AdminFeedbackControllerTest {

    @Test
    void resolveSupportsBatchClosingSameQuestionOpenFeedbacksAndRejectStatus() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForList(contains("select id, question_id, status from feedback where id = ?"), eq(77L)))
                .thenReturn(List.of(Map.of("id", 77L, "question_id", 354502, "status", "open")));
        when(jdbc.queryForList(contains("where (id = ? or (question_id = ? and status = 'open'))"),
                eq(Long.class), eq("handled"), eq("已统一修正该题解析"), eq(77L), eq(354502)))
                .thenReturn(List.of(77L, 78L, 80L, 82L));

        AdminFeedbackController controller = new AdminFeedbackController(jdbc, audit);
        Map<String, Object> res = controller.resolve(adminId, 77L,
                new AdminFeedbackController.ResolveReq("已统一修正该题解析", "handled", true));

        assertThat(res.get("updated")).isEqualTo(4);
        verify(jdbc).update(contains("insert into admin_audit_log"),
                eq(adminId), eq("feedback.resolve"), eq("feedback"), eq("77"), anyString(), any(), contains("\"affectedIds\":[77,78,80,82]"));
    }

    @Test
    void highWrongPatrolExcludesSoftDeletedAnswersAndDeletedQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new ObjectMapper());
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), any(Object[].class))).thenReturn(List.of());

        AdminFeedbackController controller = new AdminFeedbackController(jdbc, audit);
        Map<String, Object> res = controller.highWrongPatrol(30, 10, 85);

        assertThat(res.get("days")).isEqualTo(30);
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("a.deleted_at is null");
        assertThat(sql).contains("not q.deleted");
        assertThat(sql).contains("q.review_status = 'ok'");
        assertThat(sql).contains("group by a.question_id");
        assertThat(sql).doesNotContain("group by a.question_id, q.question_type, q.stem");
    }

    @Test
    void feedbackFiltersOpenByDefaultAndSupportsContactAndQuestionIdSearch() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = new AdminAuditService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), any(Object[].class))).thenReturn(List.of());

        AdminFeedbackController controller = new AdminFeedbackController(jdbc, audit);
        controller.feedback("pending", "all", "", 1, 50);
        controller.feedback("all", "contact", "#354502", 1, 50);

        List<String> sqls = sqlCaptor.getAllValues();
        assertThat(sqls.get(0)).contains("f.status = 'open'");
        assertThat(sqls.get(1)).contains("f.question_id is null").contains("f.question_id = ?");
    }

    @Test
    void resolveRejectsAlreadyHandledFeedbackWithoutOverwritingOriginalNote() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService audit = mock(AdminAuditService.class);
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForList(contains("select id, question_id, status from feedback where id = ?"), eq(88L)))
                .thenReturn(List.of(Map.of("id", 88L, "question_id", 354502, "status", "handled")));

        AdminFeedbackController controller = new AdminFeedbackController(jdbc, audit);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.resolve(adminId, 88L,
                new AdminFeedbackController.ResolveReq("覆盖备注", "rejected", false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已处理");
        verify(jdbc, never()).queryForList(contains("update feedback"), eq(Long.class), any(), any(), any());
        verifyNoInteractions(audit);
    }
}
