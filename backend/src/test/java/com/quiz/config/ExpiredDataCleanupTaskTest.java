package com.quiz.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

/**
 * 过期数据定时清理任务单元测试：验证独立清理 page_view 与令牌表，且单表异常不阻断其余清理。
 */
class ExpiredDataCleanupTaskTest {

    @Test
    void cleansAllExpiredTablesIndependentlyEvenIfOneFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(contains("delete from page_view")))
                .thenThrow(new RuntimeException("simulated lock timeout"));

        ExpiredDataCleanupTask task = new ExpiredDataCleanupTask(jdbc);
        task.cleanupExpiredRecords();

        verify(jdbc).update(contains("delete from page_view"));
        verify(jdbc).update(contains("delete from password_reset_token"));
        verify(jdbc).update(contains("delete from email_verification_token"));
    }
}
