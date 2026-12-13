package com.quiz.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 管理后台题目检视、受控快修、一键回滚与安全缓存定向清理单元测试。
 */
class AdminQuestionControllerTest {

    @Test
    void updateCallsSecurityDefinerFunctionAndEvictsBusinessCachesWithoutFlushDb() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache chapterTreeCache = mock(Cache.class);
        Cache paperDetailCache = mock(Cache.class);
        when(cacheManager.getCache("chapterTree")).thenReturn(chapterTreeCache);
        when(cacheManager.getCache("paperDetail")).thenReturn(paperDetailCache);

        AdminAuditService auditService = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForObject(contains("select admin_update_question("), eq(String.class), any(Object[].class)))
                .thenReturn("{\"ok\":true,\"auditId\":101,\"questionId\":335001,\"judgeChanged\":true,\"answersCleared\":3,\"wrongCleared\":2,\"sessionsRecalculated\":1,\"aiCacheCleared\":1}");

        AdminQuestionController controller = new AdminQuestionController(jdbc, new ObjectMapper(), cacheManager, null, auditService);
        var req = new AdminQuestionController.QuestionUpdateReq(
                "1 Byte 等于多少 bit？",
                "{\"A\":\"4\",\"B\":\"8\",\"C\":\"16\",\"D\":\"32\"}",
                "B",
                "1 字节等于 8 比特。",
                (short) 1,
                null,
                (short) 2,
                "ok",
                "good",
                false,
                "修正答案"
        );

        Map<String, Object> res = controller.update(adminId, 335001, req);
        assertThat(res.get("ok")).isEqualTo(true);
        assertThat(res.get("auditId")).isEqualTo(101);
        assertThat(res.get("answersCleared")).isEqualTo(3);

        // 验证定向清理业务 Cache 命名空间，绝不碰登录锁定或游客配额 Redis Key
        verify(chapterTreeCache).clear();
        verify(paperDetailCache).clear();
    }

    @Test
    void rollbackInvokesSecurityDefinerRollbackAndEvictsCaches() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache kpCache = mock(Cache.class);
        when(cacheManager.getCache("knowledgeSection")).thenReturn(kpCache);
        AdminAuditService auditService = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForObject(contains("select admin_rollback_question("), eq(String.class), eq(adminId), eq(88L), eq("误改恢复")))
                .thenReturn("{\"ok\":true,\"auditId\":102,\"questionId\":335001,\"judgeChanged\":false}");

        AdminQuestionController controller = new AdminQuestionController(jdbc, new ObjectMapper(), cacheManager, null, auditService);
        Map<String, Object> res = controller.rollback(adminId, 88L, new AdminQuestionController.RollbackReq("误改恢复"));

        assertThat(res.get("ok")).isEqualTo(true);
        assertThat(res.get("auditId")).isEqualTo(102);
        verify(kpCache).clear();
    }

    @Test
    void evictCacheRejectsUnknownNamespaceAndAllowsWhitelistedOrAll() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache treeCache = mock(Cache.class);
        when(cacheManager.getCache("chapterTree")).thenReturn(treeCache);
        AdminAuditService auditService = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();

        AdminQuestionController controller = new AdminQuestionController(jdbc, new ObjectMapper(), cacheManager, null, auditService);

        assertThatThrownBy(() -> controller.evictCache(adminId, new AdminQuestionController.CacheEvictReq("quiz:auth:fail")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的缓存命名空间");

        Map<String, Object> ok = controller.evictCache(adminId, new AdminQuestionController.CacheEvictReq("chapterTree"));
        assertThat(ok.get("ok")).isEqualTo(true);
        verify(treeCache, times(1)).clear();
        verify(jdbc).update(contains("insert into admin_audit_log"), eq(adminId), eq("cache.evict"), eq("cache"), eq("chapterTree"), anyString(), any(), any());
    }

    @Test
    void updateAndRollbackTolerateRedisCacheClearFailureAndClearQuestionAiCacheAudits() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache brokenCache = mock(Cache.class);
        doThrow(new RuntimeException("redis timeout")).when(brokenCache).clear();
        when(cacheManager.getCache("chapterTree")).thenReturn(brokenCache);

        AdminAuditService auditService = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();
        when(jdbc.queryForObject(contains("select admin_update_question("), eq(String.class), any(Object[].class)))
                .thenReturn("{\"ok\":true,\"auditId\":201,\"questionId\":335001,\"judgeChanged\":false}");
        when(jdbc.update("delete from ai_explain_cache where question_id = ?", 335001)).thenReturn(2);

        AdminQuestionController controller = new AdminQuestionController(jdbc, new ObjectMapper(), cacheManager, null, auditService);
        var req = new AdminQuestionController.QuestionUpdateReq(
                "题干", "{\"A\":\"1\",\"B\":\"2\"}", "A", "解析", (short) 1, null, (short) 2, "ok", "good", false, "润色");

        // 即使 Redis 缓存刷新失败，已提交的数据库快修仍应正常返回成功，不向外抛 500
        Map<String, Object> updateRes = controller.update(adminId, 335001, req);
        assertThat(updateRes.get("ok")).isEqualTo(true);
        assertThat(updateRes.get("auditId")).isEqualTo(201);

        Map<String, Object> aiRes = controller.clearQuestionAiCache(adminId, 335001);
        assertThat(aiRes.get("removed")).isEqualTo(2);
        verify(jdbc).update(contains("insert into admin_audit_log"),
                eq(adminId), eq("cache.ai_question_evict"), eq("question"), eq("335001"), anyString(), any(), any());
    }

    @Test
    void manualEvictCacheFailsWithoutWritingFakeAuditWhenRedisFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache brokenCache = mock(Cache.class);
        doThrow(new RuntimeException("redis down")).when(brokenCache).clear();
        when(cacheManager.getCache("chapterTree")).thenReturn(brokenCache);
        AdminAuditService audit = mock(AdminAuditService.class);
        UUID adminId = UUID.randomUUID();

        AdminQuestionController controller = new AdminQuestionController(jdbc, new ObjectMapper(), cacheManager, null, audit);
        assertThatThrownBy(() -> controller.evictCache(adminId, new AdminQuestionController.CacheEvictReq("all")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chapterTree");
        verifyNoInteractions(audit);
    }
}
