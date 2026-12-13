package com.quiz.stats;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 访问统计控制器单元测试：验证路径净化、敏感路由拦截、爬虫过滤，以及不在同步请求事务内执行历史表 DELETE。
 */
class StatsControllerTest {

    @Test
    void blocksAdminAndVerifyEmailPathsAndBots() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("User-Agent")).thenReturn("Mozilla/5.0 (Windows NT 10.0; Win64; x64)");

        StatsController controller = new StatsController(jdbc);

        controller.collect(new StatsController.CollectReq("/admin", "visitor_12345678", null, false), req);
        controller.collect(new StatsController.CollectReq("/ADMIN", "visitor_12345678", null, false), req);
        controller.collect(new StatsController.CollectReq("//admin/users", "visitor_12345678", null, false), req);
        controller.collect(new StatsController.CollectReq("/reset?token=secret", "visitor_12345678", null, false), req);
        controller.collect(new StatsController.CollectReq("/forgot", "visitor_12345678", null, false), req);
        controller.collect(new StatsController.CollectReq("/verify-email?token=abc", "visitor_12345678", null, false), req);

        when(req.getHeader("User-Agent")).thenReturn("Googlebot/2.1");
        controller.collect(new StatsController.CollectReq("/chapters", "visitor_12345678", null, false), req);

        verify(jdbc, never()).update(anyString(), any(), any(), any(), any());
    }

    @Test
    void recordsValidPageViewWithoutRunningInTransactionDeleteCleanup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("User-Agent")).thenReturn("Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
        when(jdbc.queryForList(anyString(), anyString(), anyString())).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(0);

        StatsController controller = new StatsController(jdbc);
        Map<String, Object> res = controller.collect(
                new StatsController.CollectReq("/chapters/40?type=1#top", "visitor_12345678", "https://www.baidu.com/s?wd=x", true),
                req);

        assertThat(res.get("ok")).isEqualTo(true);
        verify(jdbc).update(contains("insert into page_view"), eq("/chapters/40"), eq("visitor_12345678"), eq("www.baidu.com"), eq(true));
        // 核心断言：请求事务内不得执行 delete 清理语句，防止 PostgreSQL 25P02 事务回滚污染
        verify(jdbc, never()).update(contains("delete from page_view"));
    }
}
