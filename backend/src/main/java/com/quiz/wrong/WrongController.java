package com.quiz.wrong;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 错题本（读侧）：支持按题型与间隔重复状态服务端筛选与分页，突破原 300 题硬截断限制。
 */
@RestController
@RequestMapping("/api/wrong")
public class WrongController {

    private final JdbcTemplate jdbc;

    public WrongController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public Map<String, Object> list(@AuthenticationPrincipal UUID uid,
                                    @RequestParam(defaultValue = "all") String status,
                                    @RequestParam(required = false) Integer type,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        int safePage = Math.min(Math.max(page, 1), 10_000);
        int safeSize = Math.min(Math.max(size, 1), 200);
        int offset = (safePage - 1) * safeSize;
        boolean byType = type != null && type >= 1 && type <= 5;

        // 1) 全局统计（不受分页或当前 Tab 筛选截断影响）
        Map<String, Object> global = jdbc.queryForMap("""
                select count(*) as "total",
                       count(*) filter (where not w.resolved and q.review_status = 'ok') as "pending",
                       count(*) filter (where q.review_status <> 'ok') as "unavailable"
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                 where w.user_id = ? and w.deleted_at is null and not q.deleted
                """, uid);

        // 2) 各题型总错题数（供第一排题型 Tab 展示真实计数）
        List<Map<String, Object>> typeCounts = jdbc.queryForList("""
                select q.question_type as "type", count(*) as "count"
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                 where w.user_id = ? and w.deleted_at is null and not q.deleted
                 group by q.question_type
                 order by q.question_type
                """, uid);

        // 3) 当前题型维度下的五种复习状态精确计数（供第二排状态 Tab 与分页总数使用）
        String typeClause = byType ? " and q.question_type = ?" : "";
        List<Object> statusArgs = new ArrayList<>();
        statusArgs.add(uid);
        if (byType) {
            statusArgs.add(type);
        }
        Map<String, Object> statusRow = jdbc.queryForMap("""
                select count(*) as "all",
                       count(*) filter (where not w.resolved and (w.next_review_at is null or w.next_review_at <= now()) and q.review_status = 'ok') as "due",
                       count(*) filter (where not w.resolved and q.review_status = 'ok') as "pending",
                       count(*) filter (where w.wrong_count >= 2) as "frequent",
                       count(*) filter (where w.resolved) as "resolved"
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                 where w.user_id = ? and w.deleted_at is null and not q.deleted
                """ + typeClause, statusArgs.toArray());

        String safeStatus = normalizeStatus(status);
        String statusClause = statusFilterSql(safeStatus);
        int filteredTotal = toInt(statusRow.get(safeStatus));

        // 4) 当前页明细
        List<Object> rowArgs = new ArrayList<>(statusArgs);
        rowArgs.add(safeSize);
        rowArgs.add(offset);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select w.question_id      as "questionId",
                       w.wrong_count      as "wrongCount",
                       w.next_review_at   as "nextReviewAt",
                       w.resolved,
                       q.question_type    as "questionType",
                       q.review_status    as "reviewStatus",
                       (q.review_status = 'ok') as "available",
                       q.stem,
                       coalesce(c.code || ' ', '') || c.name as "kps"
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                  left join t_chapter c on c.id = q.chapter_id and not c.deleted
                 where w.user_id = ? and w.deleted_at is null and not q.deleted
                """ + typeClause + statusClause + """
                 order by w.resolved asc, w.next_review_at nulls last, w.question_id
                 limit ? offset ?
                """, rowArgs.toArray());

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        for (String key : List.of("all", "due", "pending", "frequent", "resolved")) {
            statusCounts.put(key, toInt(statusRow.get(key)));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", toInt(global.get("total")));
        out.put("pending", toInt(global.get("pending")));
        out.put("unavailable", toInt(global.get("unavailable")));
        out.put("filteredTotal", filteredTotal);
        out.put("page", safePage);
        out.put("size", safeSize);
        out.put("typeCounts", typeCounts);
        out.put("statusCounts", statusCounts);
        out.put("rows", rows);
        return out;
    }

    /** 打印用：按当前题型与复习状态返回可练习错题的题干、选项、答案和解析（单次最多 1000 题） */
    @GetMapping("/print")
    public Map<String, Object> print(@AuthenticationPrincipal UUID uid,
                                     @RequestParam(defaultValue = "all") String status,
                                     @RequestParam(required = false) Integer type) {
        boolean byType = type != null && type >= 1 && type <= 5;
        String typeClause = byType ? " and q.question_type = ?" : "";
        String statusClause = statusFilterSql(normalizeStatus(status));
        List<Object> args = new ArrayList<>();
        args.add(uid);
        if (byType) {
            args.add(type);
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select w.question_id      as "questionId",
                       w.wrong_count      as "wrongCount",
                       q.question_type    as "questionType",
                       q.stem,
                       q.option_json      as "optionJson",
                       replace(q.correct, '¦', ' 或 ') as "correct",
                       q.analysis
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                 where w.user_id = ? and w.deleted_at is null and not q.deleted and q.review_status = 'ok'
                """ + typeClause + statusClause + """
                 order by w.resolved asc, w.next_review_at nulls last, w.question_id
                 limit 1000
                """, args.toArray());
        return Map.of("rows", rows);
    }

    private static String normalizeStatus(String raw) {
        if (raw == null) {
            return "all";
        }
        return switch (raw.trim()) {
            case "due", "pending", "frequent", "resolved" -> raw.trim();
            default -> "all";
        };
    }

    private static String statusFilterSql(String status) {
        return switch (status) {
            case "due" -> " and not w.resolved and (w.next_review_at is null or w.next_review_at <= now()) and q.review_status = 'ok'";
            case "pending" -> " and not w.resolved and q.review_status = 'ok'";
            case "frequent" -> " and w.wrong_count >= 2";
            case "resolved" -> " and w.resolved";
            default -> "";
        };
    }

    private static int toInt(Object val) {
        return val instanceof Number n ? n.intValue() : 0;
    }
}
