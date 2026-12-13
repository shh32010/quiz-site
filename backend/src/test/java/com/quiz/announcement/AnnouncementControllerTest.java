package com.quiz.announcement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quiz.admin.AdminAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnnouncementControllerTest {

    private JdbcTemplate jdbc;
    private AnnouncementController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        controller = new AnnouncementController(jdbc, new ObjectMapper());
    }

    @Test
    void getAnnouncementFallsBackToDefaultWhenDbEmpty() {
        when(jdbc.queryForList(anyString())).thenReturn(List.of());

        Map<String, Object> res = controller.getAnnouncement();
        assertNotNull(res.get("version"));
        assertNotNull(res.get("title"));
        assertTrue(res.get("items") instanceof List<?>);
        assertTrue(res.get("history") instanceof List<?>);
    }

    @Test
    void updateAnnouncementValidatesRequiredFieldsAndPersists() {
        assertThrows(IllegalArgumentException.class, () -> controller.updateAnnouncement(
                new AnnouncementController.AnnouncementUpdateReq("", "标题", null, null, null, null, null)));
        assertThrows(IllegalArgumentException.class, () -> controller.updateAnnouncement(
                new AnnouncementController.AnnouncementUpdateReq("2026-11-02-3", "  ", null, null, null, null, null)));

        when(jdbc.queryForList(anyString())).thenReturn(List.of());
        var payload = new AnnouncementController.AnnouncementUpdateReq(
                "2026-11-02-3",
                "新公告标题",
                "副标题",
                "2026 年 11 月 2 日",
                "底部说明",
                List.of(Map.of("tag", "更新", "title", "条目1", "desc", "说明1")),
                List.of(Map.of("date", "2026-11-02", "text", "后台热更新公告"))
        );

        Map<String, Object> saved = controller.updateAnnouncement(payload);
        assertEquals("2026-11-02-3", saved.get("version"));
        assertEquals("新公告标题", saved.get("title"));
        verify(jdbc).update(contains("insert into site_announcement"),
                eq("2026-11-02-3"), eq("新公告标题"), eq("副标题"),
                eq("2026 年 11 月 2 日"), eq("底部说明"), anyString(), anyString());
    }

    @Test
    void updateAnnouncementDoesNotWrapDataAccessExceptionIntoBusinessMessage() {
        when(jdbc.update(contains("insert into site_announcement"),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("ERROR: relation site_announcement detail secret"));

        var payload = new AnnouncementController.AnnouncementUpdateReq(
                "2026-11-25-1", "标题", "", "", "", List.of(), List.of());

        // 数据库异常必须原样向上抛出由 ApiExceptionHandler 统一返回 500 脱敏，不得包装为 IllegalStateException
        assertThrows(DataAccessResourceFailureException.class, () -> controller.updateAnnouncement(payload));
    }

    @Test
    void getAnnouncementRefreshesAfterTtlExpires() {
        when(jdbc.queryForList(anyString()))
                .thenReturn(List.of(Map.of("version", "v1", "title", "旧公告", "subtitle", "", "date", "", "footnote", "",
                        "itemsJson", "[]", "historyJson", "[]")))
                .thenReturn(List.of(Map.of("version", "v2", "title", "新公告", "subtitle", "", "date", "", "footnote", "",
                        "itemsJson", "[]", "historyJson", "[]")));

        Map<String, Object> first = controller.getAnnouncement();
        assertEquals("v1", first.get("version"));
        // 缓存有效期内不重复查库
        Map<String, Object> hit = controller.getAnnouncement();
        assertEquals("v1", hit.get("version"));
        verify(jdbc, times(1)).queryForList(anyString());

        // 模拟 TTL 过期后重新查库
        controller.expireCacheForTest();
        Map<String, Object> refreshed = controller.getAnnouncement();
        assertEquals("v2", refreshed.get("version"));
        verify(jdbc, times(2)).queryForList(anyString());
    }

    @Test
    void updateAnnouncementRecordsBeforeSnapshotAndDoesNotPolluteCacheOnAuditFailure() {
        AdminAuditService audit = mock(AdminAuditService.class);
        AnnouncementController audited = new AnnouncementController(jdbc, new ObjectMapper(), audit);
        UUID adminId = UUID.randomUUID();

        when(jdbc.queryForList(contains("from site_announcement")))
                .thenReturn(List.of(Map.of(
                        "version", "v1",
                        "title", "旧标题",
                        "subtitle", "旧副标题",
                        "date", "2026 年 11 月 1 日",
                        "footnote", "旧说明",
                        "itemsJson", "[]",
                        "historyJson", "[]"
                )));

        // 先预热进程内缓存为 v1
        assertEquals("v1", audited.getAnnouncement().get("version"));

        // 模拟审计落库异常，断言异常抛出且内存缓存仍保留 v1 未被污染
        doThrow(new DataAccessResourceFailureException("audit failed"))
                .when(audit).record(eq(adminId), eq("announcement.update"), eq("announcement"), eq("1"), anyString(), any(), any());

        var payload = new AnnouncementController.AnnouncementUpdateReq(
                "v2", "新标题", "", "", "", List.of(), List.of());

        assertThrows(DataAccessResourceFailureException.class, () -> audited.updateAnnouncement(adminId, payload));
        assertEquals("v1", audited.getAnnouncement().get("version"));
        verify(audit).record(eq(adminId), eq("announcement.update"), eq("announcement"), eq("1"), anyString(),
                argThat(before -> before instanceof Map<?, ?> m && "v1".equals(m.get("version"))), any());
    }

    @Test
    void updateAnnouncementRefreshesMemoryCacheOnlyAfterTransactionCommits() {
        when(jdbc.queryForList(contains("from site_announcement")))
                .thenReturn(List.of(Map.of(
                        "version", "v1", "title", "旧标题", "subtitle", "", "date", "", "footnote", "",
                        "itemsJson", "[]", "historyJson", "[]")));
        assertEquals("v1", controller.getAnnouncement().get("version"));

        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            var payload = new AnnouncementController.AnnouncementUpdateReq(
                    "v2", "新标题", "", "", "", List.of(), List.of());
            controller.updateAnnouncement(payload);

            // 提交前内存缓存仍应为旧版 v1
            assertEquals("v1", controller.getAnnouncement().get("version"));

            // 模拟事务提交后触发 afterCommit 回调，此时缓存切至 v2
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            assertEquals("v2", controller.getAnnouncement().get("version"));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
