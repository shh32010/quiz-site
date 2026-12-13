package com.quiz.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 管理后台反馈工作台与近 N 天高错率异常题巡检控制器（仅 admin）。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminFeedbackController {

    private static final Set<String> ALLOWED_RESOLVE_STATUS = Set.of("handled", "rejected");
    private static final Set<String> ALLOWED_TYPES = Set.of("answer", "stem", "option", "image", "other");

    public record ResolveReq(String note, String status, Boolean applyToSameQuestion) {}

    private final JdbcTemplate jdbc;
    private final AdminAuditService audit;

    public AdminFeedbackController(JdbcTemplate jdbc, AdminAuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** 反馈分页检索（兼容 status=pending|open|handled|rejected|all，支持按类型与关键词过滤） */
    @GetMapping("/feedback")
    public Map<String, Object> feedback(@RequestParam(defaultValue = "pending") String status,
                                        @RequestParam(defaultValue = "all") String type,
                                        @RequestParam(defaultValue = "") String q,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "50") int size) {
        int p = AdminQueryUtils.clampPage(page);
        int s = Math.min(Math.max(size, 1), 200);
        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();

        String normStatus = status == null ? "pending" : status.trim().toLowerCase(Locale.ROOT);
        if ("pending".equals(normStatus) || "open".equals(normStatus)) {
            where.append(" and f.status = 'open'");
        } else if ("handled".equals(normStatus) || "rejected".equals(normStatus)) {
            where.append(" and f.status = ?");
            args.add(normStatus);
        }

        String normType = type == null ? "all" : type.trim().toLowerCase(Locale.ROOT);
        if ("contact".equals(normType)) {
            where.append(" and f.question_id is null");
        } else if (ALLOWED_TYPES.contains(normType)) {
            where.append(" and f.type = ?");
            args.add(normType);
        }

        String kw = q == null ? "" : q.trim();
        if (!kw.isEmpty()) {
            if (kw.matches("^#?\\d{1,9}$")) {
                int qid = Integer.parseInt(kw.startsWith("#") ? kw.substring(1) : kw);
                where.append(" and f.question_id = ?");
                args.add(qid);
            } else {
                String pattern = AdminQueryUtils.likeContains(kw);
                where.append(" and (f.content ilike ? or coalesce(p.username, '') ilike ? or coalesce(q.stem, '') ilike ?)");
                args.add(pattern);
                args.add(pattern);
                args.add(pattern);
            }
        }

        Integer total = jdbc.queryForObject(
                "select count(*) from feedback f left join profiles p on p.id = f.user_id left join t_question q on q.id = f.question_id" + where,
                Integer.class, args.toArray());

        List<Object> rowArgs = new ArrayList<>(args);
        rowArgs.add(s);
        rowArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select f.id, f.question_id as "questionId", f.type, f.content,
                       f.status, f.admin_note as "adminNote",
                       f.created_at as "createdAt", f.handled_at as "handledAt",
                       p.username, left(q.stem, 100) as "stemPreview",
                       q.question_type as "questionType",
                       coalesce(q.is_golden, false) as "isGolden",
                       q.review_status as "reviewStatus",
                       case when f.question_id is not null then (
                         select count(*) from feedback f2 where f2.question_id = f.question_id
                       ) else 1 end as "questionFeedbackCount",
                       case when f.question_id is not null then (
                         select count(*) from feedback f3 where f3.question_id = f.question_id and f3.status = 'open'
                       ) else 0 end as "openSameQuestionCount"
                  from feedback f
                  left join profiles p on p.id = f.user_id
                  left join t_question q on q.id = f.question_id
                """ + where + """
                 order by case when f.status = 'open' then 0 else 1 end, f.created_at desc
                 limit ? offset ?
                """, rowArgs.toArray());

        return Map.of("rows", rows, "total", total == null ? 0 : total, "page", p, "size", s);
    }

    /** 处理或驳回考生反馈（支持同题未处理报错一键批量结单） */
    @Transactional
    @PostMapping("/feedback/{id}/resolve")
    public Map<String, Object> resolve(@AuthenticationPrincipal UUID adminId,
                                       @PathVariable long id,
                                       @RequestBody(required = false) ResolveReq req) {
        String note = req == null || req.note() == null ? null : req.note().trim();
        if (note != null && note.length() > 500) {
            throw new IllegalArgumentException("处理备注不能超过 500 字");
        }
        String targetStatus = (req == null || req.status() == null || req.status().isBlank())
                ? "handled"
                : req.status().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_RESOLVE_STATUS.contains(targetStatus)) {
            throw new IllegalArgumentException("反馈状态仅支持 handled 或 rejected");
        }
        boolean batchSame = req != null && Boolean.TRUE.equals(req.applyToSameQuestion());

        List<Map<String, Object>> found = jdbc.queryForList(
                "select id, question_id, status from feedback where id = ?", id);
        if (found.isEmpty()) {
            throw new IllegalArgumentException("反馈记录不存在");
        }
        if (!"open".equals(found.getFirst().get("status"))) {
            throw new IllegalArgumentException("该反馈已处理，无需重复操作");
        }
        Object questionId = found.getFirst().get("question_id");

        List<Long> affectedIds;
        if (batchSame && questionId != null) {
            affectedIds = jdbc.queryForList("""
                    update feedback
                       set status = ?, admin_note = ?, handled_at = now()
                     where (id = ? or (question_id = ? and status = 'open'))
                       and status = 'open'
                    returning id
                    """, Long.class, targetStatus, note, id, questionId);
        } else {
            affectedIds = jdbc.queryForList("""
                    update feedback
                       set status = ?, admin_note = ?, handled_at = now()
                     where id = ?
                       and status = 'open'
                    returning id
                    """, Long.class, targetStatus, note, id);
        }
        if (affectedIds.isEmpty()) {
            throw new IllegalArgumentException("该反馈已处理，无需重复操作");
        }
        int updated = affectedIds.size();

        audit.record(adminId,
                "rejected".equals(targetStatus) ? "feedback.reject" : "feedback.resolve",
                "feedback",
                String.valueOf(id),
                (batchSame && questionId != null ? "批量" : "")
                        + ("rejected".equals(targetStatus) ? "驳回" : "处理")
                        + "反馈 #" + id + (questionId != null ? "（题 #" + questionId + "，共 " + updated + " 条）" : ""),
                found.getFirst(),
                Map.of("status", targetStatus, "note", note == null ? "" : note, "updated", updated, "affectedIds", affectedIds));

        return Map.of("updated", updated, "status", targetStatus);
    }

    /** 高错率异常题巡检榜（先按题号聚合再关联题库详情，排除已删除与已隔离题目） */
    @GetMapping("/patrol/high-wrong")
    public Map<String, Object> highWrongPatrol(@RequestParam(defaultValue = "30") int days,
                                               @RequestParam(defaultValue = "10") int minAttempts,
                                               @RequestParam(defaultValue = "85") int minWrongPct) {
        int d = Math.min(Math.max(days, 1), 180);
        int minAtt = Math.min(Math.max(minAttempts, 3), 500);
        int minPct = Math.min(Math.max(minWrongPct, 50), 100);

        List<Map<String, Object>> rows = jdbc.queryForList("""
                with agg as (
                  select a.question_id,
                         count(*) as attempts,
                         count(*) filter (where not a.is_correct) as wrong_count,
                         max(a.answered_at) as last_answer_at
                    from practice_answer a
                   where a.answered_at >= now() - (?::int * interval '1 day')
                     and a.deleted_at is null
                   group by a.question_id
                  having count(*) >= ?
                     and (100.0 * count(*) filter (where not a.is_correct) / count(*)) >= ?
                )
                select agg.question_id as "questionId",
                       q.question_type as "questionType",
                       left(q.stem, 100) as "stemPreview",
                       q.review_status as "reviewStatus",
                       q.qc_grade as "qcGrade",
                       q.is_golden as "isGolden",
                       agg.attempts,
                       agg.wrong_count as "wrongCount",
                       round(100.0 * agg.wrong_count / agg.attempts, 1) as "wrongPct",
                       agg.last_answer_at as "lastAnswerAt",
                       (select count(*) from feedback f where f.question_id = agg.question_id and f.status = 'open') as "openFeedbackCount"
                  from agg
                  join t_question q on q.id = agg.question_id
                 where not q.deleted
                   and q.review_status = 'ok'
                 order by "wrongPct" desc, agg.attempts desc
                 limit 100
                """, d, minAtt, minPct);

        return Map.of("days", d, "minAttempts", minAtt, "minWrongPct", minPct, "rows", rows);
    }
}
