package com.quiz.question;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 题目浏览服务单元测试：验证 ILIKE 通配符转义、真题排序参数化、题型汇总推导 total 与零/越界页短路。
 */
class QuestionServiceTest {

    @Test
    void searchEscapesLikeWildcards() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("escape '\\'"), eq(Integer.class), any(Object[].class)))
                .thenReturn(0);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        when(jdbc.queryForList(contains("escape '\\'"), argsCaptor.capture()))
                .thenReturn(List.of());

        QuestionService service = new QuestionService(jdbc);
        service.search("100%_a\\b", null, 1, 20);

        Object[] args = argsCaptor.getValue();
        assertThat(args[0]).isEqualTo("%100\\%\\_a\\\\b%");
    }

    @Test
    void pageUsesParameterizedPaperOrderWithoutStringInterpolation() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("group by question_type"), any(Object[].class)))
                .thenReturn(List.of(Map.of("type", 1, "count", 5L)));
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("limit ? offset ?")), any(Object[].class)))
                .thenReturn(List.of());

        QuestionService service = new QuestionService(jdbc);
        Map<String, Object> res = service.page(null, null, 280, null, null, null, 1, 20);

        assertThat(res.get("total")).isEqualTo(5);
        verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
        verify(jdbc, times(2)).queryForList(sqlCaptor.capture(), any(Object[].class));
        String sql = sqlCaptor.getAllValues().get(1);
        assertThat(sql).contains("e.paper_id = ?");
        assertThat(sql).contains("select min(e.item_order) from exam_paper_question e");
        assertThat(sql).doesNotContain("e.paper_id = 280");
        assertThat(sql).contains("case when v_question_public.has_image then");
    }

    @Test
    void pageDerivesTotalFromTypeCountsWithoutExtraCountQuery() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("group by question_type"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("type", (short) 1, "count", 5L),
                        Map.of("type", (short) 2, "count", 3)
                ));
        when(jdbc.queryForList(argThat(s -> s != null && s.contains("limit ? offset ?")), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 1001)));

        QuestionService service = new QuestionService(jdbc);

        Map<String, Object> allTypes = service.page(null, "A", null, null, null, null, 1, 20);
        assertThat(allTypes.get("total")).isEqualTo(8);

        Map<String, Object> onlyType2 = service.page(null, "A", null, null, null, 2, 1, 20);
        assertThat(onlyType2.get("total")).isEqualTo(3);

        Map<String, Object> missingType = service.page(null, "A", null, null, null, 4, 1, 20);
        assertThat(missingType.get("total")).isEqualTo(0);

        verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pageShortCircuitsRowQueryWhenTotalIsZeroOrOffsetExceedsTotal() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("group by question_type"), any(Object[].class)))
                .thenReturn(
                        List.of(),
                        List.of(Map.of("type", 1, "count", 3L))
                );

        QuestionService service = new QuestionService(jdbc);

        Map<String, Object> empty = service.page(40, null, null, null, null, null, 1, 20);
        assertThat(empty.get("total")).isEqualTo(0);
        assertThat((List<?>) empty.get("rows")).isEmpty();

        Map<String, Object> outOfRange = service.page(40, null, null, null, null, null, 2, 20);
        assertThat(outOfRange.get("total")).isEqualTo(3);
        assertThat((List<?>) outOfRange.get("rows")).isEmpty();

        verify(jdbc, never()).queryForList(argThat(s -> s != null && s.contains("limit ? offset ?")), any(Object[].class));
        verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
    }

    @Test
    void kpsMapsSectionAndNodeByChapterLevelToPreventL2AndL1Jump404() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), eq(1001)))
                .thenReturn(List.of(Map.of("id", 238, "sectionId", 238, "level", 2)));

        QuestionService service = new QuestionService(jdbc);
        List<Map<String, Object>> kps = service.kps(1001);

        assertThat(kps).hasSize(1);
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("case when c.level = 3 then c.parent_id when c.level = 2 then c.id end as \"sectionId\"");
        assertThat(sql).contains("case when c.level = 3 then c.id end as \"nodeId\"");
        assertThat(sql).contains("q.cat_l1 as \"courseCode\"");
        assertThat(sql).contains("where q.id = ? and not q.deleted");
    }

    @Test
    void pageChapterSubtreeExcludesNonLeafL2DirectQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), any(Object[].class))).thenReturn(List.of());

        QuestionService service = new QuestionService(jdbc);
        service.page(20, null, null, null, null, null, 1, 20);

        assertThat(sqlCaptor.getValue()).contains("not (is_root and level = 2 and has_children)");
    }
}
