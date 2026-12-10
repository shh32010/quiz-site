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
 * 管理后台用户检索与管控控制器（仅 admin）：
 * - 支持用户名/邮箱模糊检索、角色/封禁状态筛选与服务端分页；
 * - 仅允许非管理员账号在 user <-> unlimited 之间切换；
 * - 严禁通过 Web 接口修改管理员角色、封禁管理员或踢管理员下线。
 */
@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private static final Set<String> MUTABLE_ROLES = Set.of("user", "unlimited");

    public record RoleReq(String role) {}

    public record StatusReq(Boolean disabled) {}

    private final JdbcTemplate jdbc;
    private final AdminAuditService audit;

    public AdminUserController(JdbcTemplate jdbc, AdminAuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "") String q,
                                    @RequestParam(defaultValue = "all") String role,
                                    @RequestParam(defaultValue = "all") String status,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        int p = AdminQueryUtils.clampPage(page);
        int s = Math.min(Math.max(size, 1), 200);

        StringBuilder where = new StringBuilder(" where true");
        List<Object> args = new ArrayList<>();

        String kw = q == null ? "" : q.trim();
        if (!kw.isEmpty()) {
            String pattern = AdminQueryUtils.likeContains(kw);
            where.append(" and (p.username ilike ? or coalesce(p.email, '') ilike ? or coalesce(p.nickname, '') ilike ?)");
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
        }

        String normRole = role == null ? "all" : role.trim().toLowerCase(Locale.ROOT);
        if ("user".equals(normRole) || "unlimited".equals(normRole) || "admin".equals(normRole)) {
            where.append(" and p.role = ?");
            args.add(normRole);
        }

        String normStatus = status == null ? "all" : status.trim().toLowerCase(Locale.ROOT);
        if ("active".equals(normStatus)) {
            where.append(" and not coalesce(p.disabled, false)");
        } else if ("disabled".equals(normStatus)) {
            where.append(" and coalesce(p.disabled, false)");
        }

        Integer total = jdbc.queryForObject("select count(*) from profiles p" + where, Integer.class, args.toArray());

        List<Object> rowArgs = new ArrayList<>(args);
        rowArgs.add(s);
        rowArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select p.id, p.username, coalesce(p.email, '') as email,
                       coalesce(p.email_verified, false) as "emailVerified",
                       p.role, coalesce(p.disabled, false) as disabled,
                       p.created_at as "createdAt",
                       p.last_ip as "lastIp", p.last_login_at as "lastLoginAt",
                       (select count(*) from practice_session s where s.user_id = p.id and s.deleted_at is null) as "sessions",
                       (select count(*) from practice_answer a where a.user_id = p.id and a.deleted_at is null) as "answers",
                       (select count(distinct a2.question_id) from practice_answer a2
                         where a2.user_id = p.id
                           and a2.answered_at >= ((now() at time zone 'Asia/Shanghai')::date)::timestamp at time zone 'Asia/Shanghai') as "todayAnswers",
                       coalesce((select u.cnt from ai_usage u
                         where u.user_id = p.id and u.day = (now() at time zone 'Asia/Shanghai')::date), 0) as "todayAiUsed"
                  from profiles p
                """ + where + """
                 order by p.created_at desc
                 limit ? offset ?
                """, rowArgs.toArray());

        return Map.of("rows", rows, "total", total == null ? 0 : total, "page", p, "size", s);
    }

    /** 切换普通/免限角色（仅限 user <-> unlimited） */
    @Transactional
    @PutMapping("/{id}/role")
    public Map<String, Object> updateRole(@AuthenticationPrincipal UUID adminId,
                                          @PathVariable UUID id,
                                          @RequestBody RoleReq req) {
        String nextRole = req == null || req.role() == null ? "" : req.role().trim().toLowerCase(Locale.ROOT);
        if (!MUTABLE_ROLES.contains(nextRole)) {
            throw new IllegalArgumentException("仅支持切换为 user 或 unlimited 角色");
        }
        Map<String, Object> target = loadMutableUser(id);
        String oldRole = String.valueOf(target.get("role"));
        int updated = jdbc.update("update profiles set role = ? where id = ? and role <> 'admin'", nextRole, id);
        if (updated == 0) {
            throw new IllegalStateException("目标账号状态已变更或受保护，操作未生效");
        }

        audit.record(adminId, "user.role", "user", id.toString(),
                "修改用户「" + target.get("username") + "」角色：" + oldRole + " -> " + nextRole,
                Map.of("role", oldRole),
                Map.of("role", nextRole));
        return Map.of("ok", true, "id", id, "role", nextRole);
    }

    /** 停用或解封账号；停用时递增 token_version 秒级吊销全端会话并作废一次性令牌 */
    @Transactional
    @PutMapping("/{id}/status")
    public Map<String, Object> updateStatus(@AuthenticationPrincipal UUID adminId,
                                            @PathVariable UUID id,
                                            @RequestBody StatusReq req) {
        if (req == null || req.disabled() == null) {
            throw new IllegalArgumentException("请指定 disabled 状态");
        }
        boolean disable = req.disabled();
        Map<String, Object> target = loadMutableUser(id);
        boolean oldDisabled = Boolean.TRUE.equals(target.get("disabled"));

        // SQL 层再加 role <> 'admin' 兜底并校验受影响行数，防止并发提权后仍写伪审计
        int updated;
        if (disable) {
            updated = jdbc.update("update profiles set disabled = true, token_version = coalesce(token_version, 0) + 1 where id = ? and role <> 'admin'", id);
            if (updated == 0) {
                throw new IllegalStateException("目标账号状态已变更或受保护，操作未生效");
            }
            jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", id);
            jdbc.update("update email_verification_token set used_at = now() where profile_id = ? and used_at is null", id);
        } else {
            updated = jdbc.update("update profiles set disabled = false where id = ? and role <> 'admin'", id);
            if (updated == 0) {
                throw new IllegalStateException("目标账号状态已变更或受保护，操作未生效");
            }
        }

        audit.record(adminId,
                disable ? "user.disable" : "user.enable",
                "user",
                id.toString(),
                (disable ? "停用" : "解封") + "用户「" + target.get("username") + "」",
                Map.of("disabled", oldDisabled),
                Map.of("disabled", disable));
        return Map.of("ok", true, "id", id, "disabled", disable);
    }

    /** 强制踢下线（不改密码，仅递增 token_version 作废所有旧 JWT） */
    @Transactional
    @PostMapping("/{id}/kick")
    public Map<String, Object> kick(@AuthenticationPrincipal UUID adminId, @PathVariable UUID id) {
        Map<String, Object> target = loadMutableUser(id);
        int updated = jdbc.update("update profiles set token_version = coalesce(token_version, 0) + 1 where id = ? and role <> 'admin'", id);
        if (updated == 0) {
            throw new IllegalStateException("目标账号状态已变更或受保护，操作未生效");
        }
        audit.record(adminId, "user.kick", "user", id.toString(),
                "强制下线用户「" + target.get("username") + "」全端会话", null, null);
        return Map.of("ok", true, "id", id);
    }

    private Map<String, Object> loadMutableUser(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, username, role, coalesce(disabled, false) as disabled from profiles where id = ?", id);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("用户不存在");
        }
        Map<String, Object> target = rows.getFirst();
        if ("admin".equals(target.get("role"))) {
            throw new IllegalArgumentException("禁止通过后台接口变更或停用管理员账号");
        }
        return target;
    }
}
