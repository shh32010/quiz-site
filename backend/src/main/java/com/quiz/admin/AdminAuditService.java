package com.quiz.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 统一后台操作审计服务：将管理员的关键写操作写入只追加表 admin_audit_log。
 */
@Service
public class AdminAuditService {

    private static final Logger log = LoggerFactory.getLogger(AdminAuditService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AdminAuditService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * 写入审计记录。采用 fail-closed：写入失败直接抛出，
     * 使所在事务整体回滚，杜绝「操作已生效但无审计留痕」或事务被 PostgreSQL 静默中止。
     */
    public void record(@Nullable UUID adminId,
                       String action,
                       String targetType,
                       String targetId,
                       String summary,
                       @Nullable Object before,
                       @Nullable Object after) {
        if (adminId == null) {
            throw new IllegalStateException("缺少管理员身份，拒绝无审计留痕写入");
        }
        String beforeJson = toJsonOrNull(before);
        String afterJson = toJsonOrNull(after);
        jdbc.update("""
                insert into admin_audit_log (
                  admin_id, action, target_type, target_id, summary, before_json, after_json
                ) values (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, adminId, action, targetType, targetId, summary, beforeJson, afterJson);
    }

    @Nullable
    private String toJsonOrNull(@Nullable Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof String s) {
            return s;
        }
        try {
            return mapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.warn("序列化审计快照失败: {}", e.getMessage());
            throw new IllegalStateException("序列化审计快照失败", e);
        }
    }
}
