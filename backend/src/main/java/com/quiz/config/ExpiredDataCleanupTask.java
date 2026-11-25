package com.quiz.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 过期历史数据后台定时清理任务。
 * 统一从用户同步请求事务中剥离，避免请求内 DELETE 失败触发 PostgreSQL 25P02 事务中止以及全表扫描抖动。
 */
@Component
public class ExpiredDataCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(ExpiredDataCleanupTask.class);

    private final JdbcTemplate jdbc;

    public ExpiredDataCleanupTask(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 每日凌晨 04:15（Asia/Shanghai）独立清理过期访问统计与一次性令牌 */
    @Scheduled(cron = "0 15 4 * * *", zone = "Asia/Shanghai")
    public void cleanupExpiredRecords() {
        runSafe("page_view", "delete from page_view where created_at < now() - interval '180 days'");
        runSafe("password_reset_token", "delete from password_reset_token where created_at < now() - interval '7 days'");
        runSafe("email_verification_token", "delete from email_verification_token where created_at < now() - interval '7 days'");
    }

    private void runSafe(String table, String sql) {
        try {
            int deleted = jdbc.update(sql);
            if (deleted > 0) {
                log.info("定时清理 {} 过期记录 {} 条", table, deleted);
            }
        } catch (Exception e) {
            log.warn("定时清理 {} 失败: {}", table, e.getMessage());
        }
    }
}
