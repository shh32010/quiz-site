package com.quiz.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 管理后台操作审计日志分页检索控制器（仅 admin）。
 */
@RestController
@RequestMapping("/api/admin/audit-logs")
public class AdminAuditController {

    private final JdbcTemplate jdbc;

    public AdminAuditController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "") String action,
                                    @RequestParam(defaultValue = "") String targetType,
                                    @RequestParam(defaultValue = "") String targetId,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "30") int size) {
        int p = AdminQueryUtils.clampPage(page);
        int s = Math.min(Math.max(size, 1), 100);

        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();

        String act = action == null ? "" : action.trim();
        if (!act.isEmpty() && !"all".equalsIgnoreCase(act)) {
            where.append(" and l.action = ?");
            args.add(act);
        }

        String tt = targetType == null ? "" : targetType.trim();
        if (!tt.isEmpty() && !"all".equalsIgnoreCase(tt)) {
            where.append(" and l.target_type = ?");
            args.add(tt);
        }

        String tid = targetId == null ? "" : targetId.trim();
        if (!tid.isEmpty()) {
            String normalized = tid.startsWith("#") ? tid.substring(1) : tid;
            where.append(" and l.target_id = ?");
            args.add(normalized);
        }

        Integer total = jdbc.queryForObject("select count(*) from admin_audit_log l" + where, Integer.class, args.toArray());

        List<Object> rowArgs = new ArrayList<>(args);
        rowArgs.add(s);
        rowArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select l.id, l.admin_id as "adminId",
                       p.username as "adminUsername",
                       l.action, l.target_type as "targetType", l.target_id as "targetId",
                       l.summary,
                       l.before_json::text as "beforeJson",
                       l.after_json::text as "afterJson",
                       l.created_at as "createdAt"
                  from admin_audit_log l
                  left join profiles p on p.id = l.admin_id
                """ + where + """
                 order by l.created_at desc, l.id desc
                 limit ? offset ?
                """, rowArgs.toArray());

        return Map.of("rows", rows, "total", total == null ? 0 : total, "page", p, "size", s);
    }
}
