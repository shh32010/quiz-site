package com.quiz.admin;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 管理后台概览与趋势控制器单元测试：验证扩展指标大盘与来源/学习趋势聚合返回。
 */
class AdminControllerTest {

    @Test
    void statsReturnsCoreAndExtendedDashboardMetrics() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForMap(contains("usersUnlimited"))).thenReturn(Map.of(
                "users", 120,
                "usersUnlimited", 5,
                "activeQuestions", 44096,
                "feedbackPending", 2
        ));

        AdminController controller = new AdminController(jdbc);
        Map<String, Object> res = controller.stats();

        assertThat(res.get("users")).isEqualTo(120);
        assertThat(res.get("usersUnlimited")).isEqualTo(5);
        assertThat(res.get("activeQuestions")).isEqualTo(44096);
    }

    @Test
    void visitsClampsDaysAndReturnsReferrersAndLearningTrend() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForMap(anyString(), eq(90))).thenReturn(Map.of("pv", 500, "uv", 120, "mobilePv", 300));
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

        AdminController controller = new AdminController(jdbc);
        Map<String, Object> res = controller.visits(365);

        assertThat(res.get("days")).isEqualTo(90);
        assertThat(res).containsKeys("summary", "daily", "learningDaily", "top", "referrers");
    }
}
