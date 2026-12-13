package com.quiz.practice;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 做题历史：只返回当前用户自己的练习会话与作答明细。
 * GET /api/practice/history?page=1&size=20
 * GET /api/practice/history/{sessionId}?page=1&size=50
 */
@RestController
@RequestMapping("/api/practice/history")
public class PracticeHistoryController {

    /** 会话标题：按 mode 关联章节 / 试卷 / 知识点 / 单题 */
    private static final String TARGET_NAME = """
            case s.mode
              when 'chapter' then (select trim(coalesce(c.code, '') || ' ' || c.name) from t_chapter c where c.id = s.target_id)
              when 'chapter_random' then (select trim(coalesce(c.code, '') || ' ' || c.name) from t_chapter c where c.id = s.target_id)
              when 'paper' then (select p.name from t_exam_paper p where p.id = s.target_id)
              when 'kp' then coalesce((select trim(coalesce(c.code, '') || ' ' || c.name) from t_chapter c where c.id = s.target_id), (select k.title from t_knowledge_point k where k.id = s.target_id))
              when 'single' then (select left(q.stem, 60) from t_question q where q.id = s.target_id)
              when 'random' then case s.target_id when 4 then '随机组卷 · 理论' when 5 then '随机组卷 · 实操' else '随机组卷' end
              else null
            end
            """;

    private final JdbcTemplate jdbc;

    public PracticeHistoryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 清空当前用户的全部做题历史与错题进度；收藏不在本次清理范围。 */
    @DeleteMapping
    @Transactional
    public Map<String, Object> clear(@AuthenticationPrincipal UUID uid) {
        int wrong = jdbc.update("""
                update wrong_question set deleted_at = now(), resolved = true
                 where user_id = ? and deleted_at is null
                """, uid);
        int answers = jdbc.update("""
                update practice_answer set deleted_at = now()
                 where user_id = ? and deleted_at is null
                """, uid);
        int sessions = jdbc.update("""
                update practice_session set deleted_at = now()
                 where user_id = ? and deleted_at is null
                """, uid);
        return Map.of("ok", true, "sessions", sessions, "answers", answers, "wrong", wrong);
    }

    @GetMapping
    public Map<String, Object> list(@AuthenticationPrincipal UUID uid,
                                    @RequestParam(required = false) Integer type,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        int p = Math.min(Math.max(page, 1), 100_000);
        int s = Math.min(Math.max(size, 1), 100);
        boolean byType = type != null && type >= 1 && type <= 5;
        String typeFilter = byType
                ? " and exists (select 1 from session_question sqx join t_question qx on qx.id = sqx.question_id"
                        + " where sqx.session_id = s.id and qx.question_type = ?)"
                : "";
        List<Object> countArgs = new java.util.ArrayList<>();
        countArgs.add(uid);
        if (byType) countArgs.add(type);
        Integer total = jdbc.queryForObject(
                "select count(*) from practice_session s where s.user_id = ? and s.deleted_at is null" + typeFilter,
                Integer.class, countArgs.toArray());
        List<Object> rowArgs = new java.util.ArrayList<>(countArgs);
        rowArgs.add(s);
        rowArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select s.id, s.mode, s.target_id as "targetId",
                       s.started_at as "startedAt", s.finished_at as "finishedAt",
                       s.score, s.total_score as "totalScore",
                       (select count(*) from session_question x where x.session_id = s.id) as "questionCount",
                       coalesce(s.elapsed_sec,
                                extract(epoch from (coalesce(s.finished_at, now()) - s.started_at))::int) as "elapsedSec",
                       (select count(*) from practice_answer a where a.session_id = s.id and a.deleted_at is null) as "answeredCount",
                       (select count(*) from practice_answer a where a.session_id = s.id and a.is_correct and a.deleted_at is null) as "correctCount",
                       %s as "targetName"
                  from practice_session s
                 where s.user_id = ? and s.deleted_at is null%s
                 order by s.started_at desc
                 limit ? offset ?
                """.formatted(TARGET_NAME, typeFilter), rowArgs.toArray());
        List<Map<String, Object>> typeCounts = jdbc.queryForList("""
                select q.question_type as "type", count(distinct s.id) as "count"
                  from practice_session s
                  join session_question sq on sq.session_id = s.id
                  join t_question q on q.id = sq.question_id
                 where s.user_id = ? and s.deleted_at is null
                 group by q.question_type
                 order by q.question_type
                """, uid);
        Integer totalAll = jdbc.queryForObject(
                "select count(*) from practice_session where user_id = ? and deleted_at is null", Integer.class, uid);
        return Map.of("total", total == null ? 0 : total, "totalAll", totalAll == null ? 0 : totalAll,
                "page", p, "size", s, "rows", rows, "typeCounts", typeCounts);
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<?> detail(@AuthenticationPrincipal UUID uid,
                                    @PathVariable long sessionId,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        List<Map<String, Object>> sessions = jdbc.queryForList("""
                select s.id, s.mode, s.target_id as "targetId",
                       s.started_at as "startedAt", s.finished_at as "finishedAt",
                       s.score, s.total_score as "totalScore",
                       (select count(*) from session_question x where x.session_id = s.id) as "questionCount",
                       coalesce(s.elapsed_sec,
                                extract(epoch from (coalesce(s.finished_at, now()) - s.started_at))::int) as "elapsedSec",
                       %s as "targetName",
                       p.question_count as "paperQuestionCount", p.score as "paperScore"
                  from practice_session s
                  left join t_exam_paper p on p.id = s.target_id and s.mode = 'paper'
                 where s.id = ? and s.user_id = ? and s.deleted_at is null
                """.formatted(TARGET_NAME), sessionId, uid);
        if (sessions.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "记录不存在"));
        }

        int p = Math.min(Math.max(page, 1), 100_000);
        int s = Math.min(Math.max(size, 1), 200);
        Integer total = jdbc.queryForObject(
                "select count(*) from practice_answer where session_id = ? and user_id = ? and deleted_at is null",
                Integer.class, sessionId, uid);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select a.question_id as "questionId", a.user_answer as "userAnswer",
                       a.is_correct as "isCorrect", a.score_got as "scoreGot",
                       a.answered_at as "answeredAt",
                       q.question_type as "questionType", q.stem, q.score,
                       q.blank_count as "blankCount", replace(q.correct, '¦', ' 或 ') as "correct", q.analysis,
                       q.qc_grade as "qcGrade",
                       case when q.has_image then (select substring(tc.content from '/qimg/[A-Za-z0-9._-]+')
                          from t_text_content tc where tc.id = q.info_text_content_id) end as "imageUrl",
                       case when q.has_image then (select string_agg(m[1], ',')
                          from t_text_content tc, regexp_matches(tc.content, '(/qimg/[A-Za-z0-9._-]+)', 'g') m
                         where tc.id = q.info_text_content_id) end as "imageUrls"
                  from practice_answer a
                  join t_question q on q.id = a.question_id
                 where a.session_id = ? and a.user_id = ? and a.deleted_at is null
                 order by a.answered_at, a.id
                 limit ? offset ?
                """, sessionId, uid, s, (p - 1) * s);
        return ResponseEntity.ok(Map.of("session", sessions.get(0),
                "total", total == null ? 0 : total, "page", p, "size", s, "rows", rows));
    }
}
