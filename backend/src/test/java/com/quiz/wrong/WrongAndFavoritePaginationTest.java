package com.quiz.wrong;

import com.quiz.favorite.FavoriteController;
import com.quiz.practice.UserMarksController;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 错题本分页、收藏夹分页与轻量用户标记汇总接口单元测试（突破 300 题硬截断限制）。
 */
class WrongAndFavoritePaginationTest {

    @Test
    void wrongListReturnsUncappedTotalsStatusCountsAndPaginatedRows() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForMap(contains("count(*) as \"total\""), eq(uid)))
                .thenReturn(Map.of("total", 460L, "pending", 320L, "unavailable", 5L));
        when(jdbc.queryForList(contains("group by q.question_type"), eq(uid)))
                .thenReturn(List.of(Map.of("type", 1, "count", 300L), Map.of("type", 2, "count", 160L)));
        when(jdbc.queryForMap(contains("count(*) filter"), eq(uid), eq(1)))
                .thenReturn(Map.of("all", 300L, "due", 120L, "pending", 210L, "frequent", 85L, "resolved", 90L));
        when(jdbc.queryForList(contains("limit ? offset ?"), eq(uid), eq(1), eq(50), eq(50)))
                .thenReturn(List.of(Map.of("questionId", 350001, "questionType", 1, "wrongCount", 3, "resolved", false, "stem", "第2页错题")));

        WrongController controller = new WrongController(jdbc);
        Map<String, Object> res = controller.list(uid, "frequent", 1, 2, 50);

        assertThat(res.get("total")).isEqualTo(460);
        assertThat(res.get("pending")).isEqualTo(320);
        assertThat(res.get("unavailable")).isEqualTo(5);
        assertThat(res.get("filteredTotal")).isEqualTo(85);
        assertThat(res.get("page")).isEqualTo(2);
        assertThat(res.get("size")).isEqualTo(50);
        assertThat((List<?>) res.get("rows")).hasSize(1);
    }

    @Test
    void favoriteListSupportsServerPaginationWithUncappedTotal() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(contains("select count(*) from favorite_question"), eq(Integer.class), eq(uid)))
                .thenReturn(380);
        when(jdbc.queryForList(contains("from favorite_question f"), eq(uid), eq(50), eq(350)))
                .thenReturn(List.of(Map.of("questionId", 360001, "questionType", 1, "stem", "第8页收藏", "reviewStatus", "ok", "available", true)));

        FavoriteController controller = new FavoriteController(jdbc);
        Map<String, Object> res = controller.list(uid, 8, 50);

        assertThat(res.get("total")).isEqualTo(380);
        assertThat(res.get("page")).isEqualTo(8);
        assertThat(res.get("size")).isEqualTo(50);
        assertThat((List<?>) res.get("rows")).hasSize(1);
        verify(jdbc).queryForList(contains("q.review_status as \"reviewStatus\""), eq(uid), eq(50), eq(350));
    }

    @Test
    void userMarksReturnsAllLightweightIdsWithoutStemOr300Cap() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from wrong_question w"), eq(uid)))
                .thenReturn(List.of(Map.of("questionId", 101, "wrongCount", 2, "resolved", false)));
        when(jdbc.queryForList(contains("from favorite_question f"), eq(Integer.class), eq(uid)))
                .thenReturn(List.of(101, 205, 999));

        UserMarksController controller = new UserMarksController(jdbc);
        Map<String, Object> res = controller.marks(uid);

        assertThat((List<?>) res.get("wrong")).hasSize(1);
        assertThat((List<?>) res.get("favorites")).isEqualTo(List.of(101, 205, 999));
    }

    @Test
    void wrongDueAndPendingExcludeQuarantinedPrintFormatsPipesAndFavoriteChecksQuestion() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        ArgumentCaptor<String> wrongSql = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForMap(anyString(), any(Object[].class)))
                .thenReturn(Map.of("total", 0L, "pending", 0L, "unavailable", 0L,
                        "all", 0L, "due", 0L, "frequent", 0L, "resolved", 0L));
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

        WrongController wrongController = new WrongController(jdbc);
        wrongController.list(uid, "due", null, 1, 50);
        wrongController.print(uid, "pending", null);

        verify(jdbc, times(2)).queryForMap(wrongSql.capture(), eq(uid));
        assertThat(wrongSql.getAllValues().get(1)).contains("count(*) filter (where not w.resolved and (w.next_review_at is null or w.next_review_at <= now()) and q.review_status = 'ok') as \"due\"");
        assertThat(wrongSql.getAllValues().get(1)).contains("count(*) filter (where not w.resolved and q.review_status = 'ok') as \"pending\"");

        ArgumentCaptor<String> rowsSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(3)).queryForList(rowsSql.capture(), any(Object[].class));
        assertThat(rowsSql.getAllValues().get(1)).contains("and q.review_status = 'ok'");
        assertThat(rowsSql.getAllValues().get(2)).contains("replace(q.correct, '¦', ' 或 ') as \"correct\"");

        FavoriteController fav = new FavoriteController(jdbc);
        when(jdbc.update(contains("insert into favorite_question"), eq(uid), eq(999999))).thenReturn(0);
        assertThatThrownBy(() -> fav.add(uid, 999999))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("题目不存在");

        ArgumentCaptor<String> checkSql = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForObject(checkSql.capture(), eq(Integer.class), eq(uid), eq(101))).thenReturn(0);
        fav.check(uid, 101);
        assertThat(checkSql.getValue()).contains("join t_question q on q.id = f.question_id").contains("not q.deleted");
    }
}
