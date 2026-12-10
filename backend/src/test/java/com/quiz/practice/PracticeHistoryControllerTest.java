package com.quiz.practice;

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
 * 做题历史控制器单元测试：验证作答统计子查询过滤已软删除记录。
 */
class PracticeHistoryControllerTest {

    @Test
    void listExcludesSoftDeletedAnswersInSubqueries() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(contains("from practice_session s"), eq(Integer.class), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.queryForObject(contains("from practice_session where user_id = ?"), eq(Integer.class), eq(uid)))
                .thenReturn(0);
        ArgumentCaptor<String> listSqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(listSqlCaptor.capture(), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("group by q.question_type"), eq(uid)))
                .thenReturn(List.of());

        PracticeHistoryController controller = new PracticeHistoryController(jdbc);
        Map<String, Object> res = controller.list(uid, null, 1, 20);

        assertThat(res.get("total")).isEqualTo(0);
        String sql = listSqlCaptor.getValue();
        assertThat(sql).contains("from practice_answer a where a.session_id = s.id and a.deleted_at is null");
        assertThat(sql).contains("from practice_answer a where a.session_id = s.id and a.is_correct and a.deleted_at is null");
    }

    @Test
    void detailShortCircuitsImageExtractionWhenHasImageIsFalse() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        long sessionId = 42L;

        when(jdbc.queryForList(contains("from practice_session s"), eq(sessionId), eq(uid)))
                .thenReturn(List.of(Map.of("id", sessionId, "mode", "chapter")));
        when(jdbc.queryForObject(contains("select count(*) from practice_answer"), eq(Integer.class), eq(sessionId), eq(uid)))
                .thenReturn(1);
        ArgumentCaptor<String> detailSqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(detailSqlCaptor.capture(), eq(sessionId), eq(uid), eq(50), eq(0)))
                .thenReturn(List.of());

        PracticeHistoryController controller = new PracticeHistoryController(jdbc);
        var resp = controller.detail(uid, sessionId, 1, 50);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        String sql = detailSqlCaptor.getValue();
        assertThat(sql).containsPattern("(?is)case\\s+when\\s+q\\.has_image\\s+then.*?end\\s+as\\s+\"imageUrl\"");
        assertThat(sql).containsPattern("(?is)case\\s+when\\s+q\\.has_image\\s+then.*?end\\s+as\\s+\"imageUrls\"");
    }

    @Test
    void listAndDetailClampOversizedPageToPreventOffsetIntegerOverflow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(contains("from practice_session s"), eq(Integer.class), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.queryForObject(contains("from practice_session where user_id = ?"), eq(Integer.class), eq(uid)))
                .thenReturn(0);
        when(jdbc.queryForList(contains("from practice_session s"), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("group by q.question_type"), eq(uid)))
                .thenReturn(List.of());

        PracticeHistoryController controller = new PracticeHistoryController(jdbc);
        Map<String, Object> listRes = controller.list(uid, null, 50_000_000, 100);
        assertThat(listRes.get("page")).isEqualTo(100_000);
        verify(jdbc).queryForList(contains("from practice_session s"), eq(uid), eq(100), eq((100_000 - 1) * 100));

        when(jdbc.queryForList(contains("from practice_session s"), eq(42L), eq(uid)))
                .thenReturn(List.of(Map.of("id", 42L, "mode", "chapter")));
        when(jdbc.queryForObject(contains("select count(*) from practice_answer"), eq(Integer.class), eq(42L), eq(uid)))
                .thenReturn(0);
        when(jdbc.queryForList(contains("from practice_answer a"), eq(42L), eq(uid), eq(50), eq((100_000 - 1) * 50)))
                .thenReturn(List.of());

        var detailResp = controller.detail(uid, 42L, 50_000_000, 50);
        assertThat(detailResp.getStatusCode().value()).isEqualTo(200);
        verify(jdbc).queryForList(contains("from practice_answer a"), eq(42L), eq(uid), eq(50), eq((100_000 - 1) * 50));
    }
}
