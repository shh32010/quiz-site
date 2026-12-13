package com.quiz.practice;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 刷题服务单元测试：验证每日 200 题限额、同题重做免占新额度与 admin/unlimited 免限角色。
 */
class PracticeServiceTest {

    @Test
    void regularUserBlockedWhen200OtherQuestionsAlreadyAnsweredToday() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from practice_session s"), eq(10L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false)));
        when(jdbc.queryForObject(contains("from session_question sq"), eq(Integer.class), eq(10L), eq(1001)))
                .thenReturn(1);
        when(jdbc.queryForObject(eq("select role from profiles where id = ?"), eq(String.class), eq(uid)))
                .thenReturn("user");
        when(jdbc.queryForList(startsWith("select pg_advisory_xact_lock"), anyString()))
                .thenReturn(List.of());
        // 除当前题 1001 以外，今日已答满 200 道不同题 -> 拦截第 201 道新题
        when(jdbc.queryForObject(contains("count(distinct question_id)"), eq(Integer.class), eq(uid), eq(1001)))
                .thenReturn(200);

        PracticeService service = new PracticeService(jdbc);
        assertThatThrownBy(() -> service.submit(10L, 1001, "A", uid))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("200 题上限");
    }

    @Test
    void unlimitedAndAdminRolesBypassDailyLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from practice_session s"), eq(10L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false)));
        when(jdbc.queryForObject(contains("from session_question sq"), eq(Integer.class), eq(10L), eq(1001)))
                .thenReturn(1);
        when(jdbc.queryForObject(eq("select role from profiles where id = ?"), eq(String.class), eq(uid)))
                .thenReturn("unlimited");
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString()))
                .thenReturn("");
        when(jdbc.queryForObject(startsWith("select submit_answer"), eq(String.class), eq(10L), eq(1001), eq("A")))
                .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2}");

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> res = service.submit(10L, 1001, "A", uid);

        assertThat(res.get("is_correct")).isEqualTo(true);
        verify(jdbc, never()).queryForObject(contains("count(distinct question_id)"), eq(Integer.class), any(), any());
    }

    @Test
    void submitRejectsForeignSessionBeforeCheckingQuestionMembership() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID attacker = UUID.randomUUID();

        when(jdbc.queryForList(contains("from practice_session s"), eq(999L), eq(attacker)))
                .thenReturn(List.of());

        PracticeService service = new PracticeService(jdbc);
        assertThatThrownBy(() -> service.submit(999L, 1001, "A", attacker))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("会话无效");
        // 未通过归属校验时，绝不能再去查 session_question，防止探测他人会话题目
        verify(jdbc, never()).queryForObject(contains("from session_question"), eq(Integer.class), any(), any());
    }

    @Test
    void nextExcludesSoftDeletedAnswersFromAnsweredCount() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(startsWith("select count(*) from practice_session"), eq(Integer.class), eq(10L), eq(uid)))
                .thenReturn(1);
        when(jdbc.queryForList(contains("from session_question sq"), eq(10L)))
                .thenReturn(List.of());

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> res = service.next(10L, uid);

        assertThat(res.get("kind")).isEqualTo("done");
        verify(jdbc).queryForList(
                contains("select count(*) from practice_answer a where a.session_id = sq.session_id and a.deleted_at is null"),
                eq(10L));
    }

    @Test
    void wrongModeSupportsDueAndFrequentTargetFilters() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("w.next_review_at <= now()"), eq(Integer.class), any(Object[].class)))
                .thenReturn(List.of(2001, 2002));
        when(jdbc.queryForObject(startsWith("insert into practice_session"), eq(Long.class), eq(uid), eq("wrong"), isNull()))
                .thenReturn(99L);

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> res = service.start(uid, "wrong", "due", 20, null);

        assertThat(res.get("sessionId")).isEqualTo(99L);
        assertThat(res.get("count")).isEqualTo(2);
        verify(jdbc).queryForList(contains("not w.resolved and (w.next_review_at is null or w.next_review_at <= now())"),
                eq(Integer.class), any(Object[].class));
    }

    @Test
    void kpModeQueriesBothChapterIdAndQuestionKp() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("not kp.deleted"),
                eq(Integer.class), eq(239), eq(239), eq(20)))
                .thenReturn(List.of(101, 102));
        when(jdbc.queryForObject(startsWith("insert into practice_session"), eq(Long.class), eq(uid), eq("kp"), eq(239)))
                .thenReturn(100L);

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> res = service.start(uid, "kp", "239", 20, null);

        assertThat(res.get("sessionId")).isEqualTo(100L);
        assertThat(res.get("count")).isEqualTo(2);
    }

    @Test
    void chapterRandomStatusUsesQuestionCountTimes75AndDisablesAutoSubmit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(startsWith("select count(*) from practice_session"), eq(Integer.class), eq(88L), eq(uid)))
                .thenReturn(1);
        // 未超时：40 题 -> 3000 秒，已用时 120 秒
        when(jdbc.queryForMap(contains("when s.mode = 'chapter_random'"), eq(88L)))
                .thenReturn(Map.of(
                        "startedAt", "2026-11-13T09:00:00Z",
                        "mode", "chapter_random",
                        "limitSec", 3000,
                        "elapsedSec", 120));

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> active = service.status(88L, uid);
        assertThat(active.get("mode")).isEqualTo("chapter_random");
        assertThat(active.get("limitSec")).isEqualTo(3000);
        assertThat(active.get("remainingSec")).isEqualTo(2880);
        assertThat(active.get("overtimeSec")).isEqualTo(0);
        assertThat(active.get("expired")).isEqualTo(false);
        assertThat(active.get("autoSubmit")).isEqualTo(false);

        // 已超时：24 题 -> 1800 秒，已用时 1935 秒 -> 只提醒不强制（autoSubmit=false, overtimeSec=135）
        when(jdbc.queryForMap(contains("when s.mode = 'chapter_random'"), eq(88L)))
                .thenReturn(Map.of(
                        "startedAt", "2026-11-13T09:00:00Z",
                        "mode", "chapter_random",
                        "limitSec", 1800,
                        "elapsedSec", 1935));

        Map<String, Object> overtime = service.status(88L, uid);
        assertThat(overtime.get("limitSec")).isEqualTo(1800);
        assertThat(overtime.get("remainingSec")).isEqualTo(0);
        assertThat(overtime.get("overtimeSec")).isEqualTo(135);
        assertThat(overtime.get("expired")).isEqualTo(true);
        assertThat(overtime.get("autoSubmit")).isEqualTo(false);
    }

    @Test
    void paperAndRandomStatusKeepAutoSubmitEnabledWhenTimed() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForObject(startsWith("select count(*) from practice_session"), eq(Integer.class), eq(77L), eq(uid)))
                .thenReturn(1);
        when(jdbc.queryForMap(contains("when s.mode = 'chapter_random'"), eq(77L)))
                .thenReturn(Map.of(
                        "startedAt", "2026-11-13T09:00:00Z",
                        "mode", "random",
                        "limitSec", 6000,
                        "elapsedSec", 6005));

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> res = service.status(77L, uid);
        assertThat(res.get("expired")).isEqualTo(true);
        assertThat(res.get("autoSubmit")).isEqualTo(true);
        assertThat(res.get("remainingSec")).isEqualTo(0);
    }

    @Test
    void submitUsesSecurityContextAuthorityWithoutQueryingProfilesAgain() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                uid, null, List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"),
                new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_UNLIMITED")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            when(jdbc.queryForList(contains("from practice_session s"), eq(10L), eq(uid)))
                    .thenReturn(List.of(Map.of("finished", false)));
            when(jdbc.queryForObject(contains("from session_question sq"), eq(Integer.class), eq(10L), eq(1001)))
                    .thenReturn(1);
            when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString()))
                    .thenReturn("");
            when(jdbc.queryForObject(startsWith("select submit_answer"), eq(String.class), eq(10L), eq(1001), eq("A")))
                    .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2}");

            PracticeService service = new PracticeService(jdbc);
            Map<String, Object> res = service.submit(10L, 1001, "A", uid);

            assertThat(res.get("is_correct")).isEqualTo(true);
            // 已从 SecurityContext 得知 ROLE_UNLIMITED，不再二次查询 profiles 表
            verify(jdbc, never()).queryForObject(eq("select role from profiles where id = ?"), eq(String.class), any());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void submitAndFinishUseForUpdateAndFilterUnavailableQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);

        when(jdbc.queryForList(contains("from practice_session s"), eq(11L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false)));
        when(jdbc.queryForObject(contains("from session_question sq"), eq(Integer.class), eq(11L), eq(2001)))
                .thenReturn(1);
        when(jdbc.queryForObject(eq("select role from profiles where id = ?"), eq(String.class), eq(uid)))
                .thenReturn("unlimited");
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString())).thenReturn("");
        when(jdbc.queryForObject(startsWith("select submit_answer"), eq(String.class), eq(11L), eq(2001), eq("A")))
                .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2}");

        PracticeService service = new PracticeService(jdbc);
        service.submit(11L, 2001, "A", uid);
        verify(jdbc).queryForList(sqlCaptor.capture(), eq(11L), eq(uid));
        assertThat(sqlCaptor.getValue().toLowerCase()).contains("for update");

        // finish 同样锁定会话并在汇总满分/总题数时排除软删与隔离题
        when(jdbc.queryForList(contains("from practice_session s"), eq(12L), eq(uid)))
                .thenReturn(List.of(Map.of("score", 2, "totalScore", 2, "correctCount", 1, "questionCount", 1)));
        when(jdbc.queryForObject(contains("sum(q.score)"), eq(Integer.class), eq(12L))).thenReturn(2);
        when(jdbc.queryForObject(startsWith("select finish_session"), eq(String.class), eq(12L), eq(2)))
                .thenReturn("{\"score\":2,\"total_score\":2,\"correct_count\":1,\"question_count\":1}");
        when(jdbc.queryForObject(argThat((String s) -> s != null && s.contains("select count(*)")
                && s.contains("from session_question sq")), eq(Integer.class), eq(12L))).thenReturn(1);
        when(jdbc.queryForList(contains("join t_exam_paper p"), eq(12L))).thenReturn(List.of());

        service.finish(12L, uid);
        org.mockito.ArgumentCaptor<String> finishSql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(finishSql.capture(), eq(12L), eq(uid));
        assertThat(finishSql.getValue().toLowerCase()).contains("for update");
        verify(jdbc).queryForObject(argThat((String s) -> s != null && s.contains("sum(q.score)")
                && s.contains("not q.deleted") && s.contains("q.review_status = 'ok'")), eq(Integer.class), eq(12L));
        verify(jdbc).queryForObject(argThat((String s) -> s != null && s.contains("select count(*)")
                && s.contains("from session_question sq")
                && s.contains("not q.deleted") && s.contains("q.review_status = 'ok'")), eq(Integer.class), eq(12L));
    }

    @Test
    void nextSheetAndItemExcludeSoftDeletedAndQuarantinedQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        when(jdbc.queryForObject(startsWith("select count(*) from practice_session"), eq(Integer.class), eq(15L), eq(uid)))
                .thenReturn(1);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), eq(15L))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), eq(15L), eq(1))).thenReturn(List.of());

        PracticeService service = new PracticeService(jdbc);
        service.next(15L, uid);
        service.sheet(15L, uid);
        service.item(15L, 1, uid);

        verify(jdbc).queryForList(argThat((String s) -> s != null && s.contains("a.id is null")
                && s.contains("not q.deleted") && s.contains("q.review_status = 'ok'")), eq(15L));
        verify(jdbc).queryForList(argThat((String s) -> s != null && s.contains("sq.item_order as \"itemOrder\"")
                && s.contains("not q.deleted") && s.contains("q.review_status = 'ok'")
                && !s.contains("a.id is null") && !s.contains("sq.item_order = ?")), eq(15L));
        verify(jdbc).queryForList(argThat((String s) -> s != null && s.contains("sq.item_order = ?")
                && s.contains("not q.deleted") && s.contains("q.review_status = 'ok'")), eq(15L), eq(1));
    }

    @Test
    void startChapterSubtreeExcludesNonLeafL2DirectQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), eq(Integer.class), any(Object[].class)))
                .thenReturn(List.of(101));
        when(jdbc.queryForObject(startsWith("insert into practice_session"), eq(Long.class), eq(uid), eq("chapter"), eq(20)))
                .thenReturn(88L);

        PracticeService service = new PracticeService(jdbc);
        service.start(uid, "chapter", "20", 20, null);

        assertThat(sqlCaptor.getValue()).contains("not (is_root and level = 2 and has_children)");
    }

    @Test
    void submitRejectsTimedOutPaperAndRandomExamsButAllowsGraceAndChapterRandom() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        // 1) paper 超时（超过 limitSec + 15 秒）：直接拦截，不得写 practice_answer
        when(jdbc.queryForList(contains("from practice_session s"), eq(20L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false, "mode", "paper", "limitSec", 1200, "elapsedSec", 1216)));
        PracticeService service = new PracticeService(jdbc);
        assertThatThrownBy(() -> service.submit(20L, 1001, "A", uid))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("考试已超时");
        verify(jdbc, never()).queryForObject(startsWith("select submit_answer"), eq(String.class), any(), any(), any());

        // 2) random 超时（超过 6000 + 15 秒）：同样拦截
        when(jdbc.queryForList(contains("from practice_session s"), eq(21L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false, "mode", "random", "limitSec", 6000, "elapsedSec", 6020)));
        assertThatThrownBy(() -> service.submit(21L, 1001, "A", uid))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("考试已超时");

        // 3) 15 秒宽限期内 & chapter_random 超时：允许继续提交
        when(jdbc.queryForList(contains("from practice_session s"), eq(22L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false, "mode", "paper", "limitSec", 1200, "elapsedSec", 1210)));
        when(jdbc.queryForList(contains("from practice_session s"), eq(23L), eq(uid)))
                .thenReturn(List.of(Map.of("finished", false, "mode", "chapter_random", "limitSec", 1200, "elapsedSec", 5000)));
        when(jdbc.queryForObject(contains("from session_question sq"), eq(Integer.class), anyLong(), eq(1001)))
                .thenReturn(1);
        when(jdbc.queryForObject(eq("select role from profiles where id = ?"), eq(String.class), eq(uid)))
                .thenReturn("unlimited");
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), anyString())).thenReturn("");
        when(jdbc.queryForObject(startsWith("select submit_answer"), eq(String.class), anyLong(), eq(1001), eq("A")))
                .thenReturn("{\"is_correct\":true,\"score_got\":2,\"max_score\":2}");

        assertThat(service.submit(22L, 1001, "A", uid).get("is_correct")).isEqualTo(true);
        assertThat(service.submit(23L, 1001, "A", uid).get("is_correct")).isEqualTo(true);
    }

    @Test
    void resumeFiltersTimedOutRandomSessionsAndUnavailableQuestions() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), eq(uid))).thenReturn(List.of());

        PracticeService service = new PracticeService(jdbc);
        service.resume(uid);

        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("s.mode <> 'random'");
        assertThat(sql).contains("when 4 then 6000 when 5 then 3000");
        assertThat(sql).contains("not qx.deleted and qx.review_status = 'ok'");
    }

    @Test
    @SuppressWarnings("unchecked")
    void startCreatesSessionWithOrderedQuestionsAndRejectsInvalidTargetOrMode() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        PracticeService service = new PracticeService(jdbc);

        assertThatThrownBy(() -> service.start(uid, "chapter", "not-a-number", 20, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("数字");
        assertThatThrownBy(() -> service.start(uid, "invalid_mode", "1", 20, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mode 非法");

        when(jdbc.queryForList(contains("and cat_l1 = ?"),
                eq(Integer.class), eq("A"), eq(10)))
                .thenReturn(List.of(101, 102));
        when(jdbc.queryForObject(contains("insert into practice_session"), eq(Long.class),
                eq(uid), eq("course"), isNull()))
                .thenReturn(88L);

        Map<String, Object> created = service.start(uid, "course", "A", 10, null);
        assertThat(created).containsEntry("sessionId", 88L).containsEntry("count", 2);

        org.mockito.ArgumentCaptor<List<Object[]>> batchCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(startsWith("insert into session_question"), batchCaptor.capture());
        List<Object[]> rows = batchCaptor.getValue();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsExactly(88L, 1, 101);
        assertThat(rows.get(1)).containsExactly(88L, 2, 102);
    }

    @Test
    void finishReturnsExistingSettlementIdempotentlyWhenAlreadyFinished() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        when(jdbc.queryForList(contains("from practice_session s"), eq(90L), eq(uid)))
                .thenReturn(List.of(Map.of(
                        "finishedAt", java.sql.Timestamp.from(java.time.Instant.now()),
                        "score", 8,
                        "totalScore", 10,
                        "correctCount", 4,
                        "questionCount", 5
                )));
        when(jdbc.queryForList(contains("join t_exam_paper p on p.id = s.target_id"), eq(90L)))
                .thenReturn(List.of());

        PracticeService service = new PracticeService(jdbc);
        Map<String, Object> out = service.finish(90L, uid);

        assertThat(out).containsEntry("score", 8)
                .containsEntry("total_score", 10)
                .containsEntry("correct_count", 4)
                .containsEntry("question_count", 5);
        verify(jdbc, never()).queryForObject(startsWith("select finish_session"), eq(String.class), anyLong(), any());
    }

    @Test
    void reviewVerifiesOwnershipBindsUserAndAttachesQcGrade() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();

        // 1) 非本人或已软删会话 -> 拒绝访问且不调用 get_answer
        when(jdbc.queryForObject(contains("from practice_session where id = ? and user_id = ?"),
                eq(Integer.class), eq(77L), eq(uid)))
                .thenReturn(0);
        PracticeService service = new PracticeService(jdbc);
        assertThatThrownBy(() -> service.review(77L, 1001, uid))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("会话无效");
        verify(jdbc, never()).queryForObject(startsWith("select get_answer"), eq(String.class), anyLong(), anyInt());

        // 2) 本人会话 -> 绑定主体后调用 get_answer，并容错空 qc_grade
        when(jdbc.queryForObject(contains("from practice_session where id = ? and user_id = ?"),
                eq(Integer.class), eq(78L), eq(uid)))
                .thenReturn(1);
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString())))
                .thenReturn("");
        when(jdbc.queryForObject("select get_answer(?, ?)::text", String.class, 78L, 1001))
                .thenReturn("{\"correct\":\"A 或 B\",\"analysis\":\"解析内容\"}");
        when(jdbc.queryForObject("select qc_grade from t_question where id = ?", String.class, 1001))
                .thenReturn(null);

        Map<String, Object> res = service.review(78L, 1001, uid);
        assertThat(res).containsEntry("correct", "A 或 B")
                .containsEntry("analysis", "解析内容")
                .containsEntry("qcGrade", "");
    }
}
