package com.quiz.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 管理员处理忘记密码：查看待处理/历史工单、生成临时密码、驳回无效工单并记录审计日志。
 */
@RestController
@RequestMapping("/api/admin/password-resets")
public class AdminPasswordResetController {

    private static final Logger log = LoggerFactory.getLogger(AdminPasswordResetController.class);

    public record ResetReq(String username) {}

    public record RejectReq(String note) {}

    /** 标识业务层面目标账号不可重置（账号不存在、格式非法或系管理员），用于精准区分基础设施异常 */
    private static final class InvalidResetTargetException extends IllegalArgumentException {
        InvalidResetTargetException(String message) {
            super(message);
        }
    }

    private record ResetOutcome(String userId, Map<String, Object> body) {}

    private static final String ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final TransactionTemplate tx;
    private final AdminAuditService audit;
    private final SecureRandom random = new SecureRandom();

    public AdminPasswordResetController(JdbcTemplate jdbc, PasswordEncoder encoder, TransactionTemplate tx) {
        this(jdbc, encoder, tx, null);
    }

    @Autowired
    public AdminPasswordResetController(JdbcTemplate jdbc,
                                        PasswordEncoder encoder,
                                        TransactionTemplate tx,
                                        @Nullable AdminAuditService audit) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.tx = tx;
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "open") String status) {
        String norm = status == null ? "open" : status.trim().toLowerCase(Locale.ROOT);
        String where = "all".equals(norm) ? "" : " where status = 'open'";
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select id, username, contact, note, status,
                       admin_note as "adminNote",
                       created_at as "createdAt",
                       handled_at as "handledAt"
                  from password_reset_request
                """ + where + """
                 order by case when status = 'open' then 0 else 1 end, created_at desc
                 limit 200
                """);
        return Map.of("rows", rows);
    }

    /** 直接按用户名重置（管理员页面用），统一按 password_reset_request -> profiles 顺序加锁防死锁，并将 BCrypt 移至事务外 */
    @PostMapping("/reset")
    public Map<String, Object> reset(@AuthenticationPrincipal UUID adminId, @RequestBody ResetReq req) {
        String username = req == null || req.username() == null ? "" : req.username().trim();
        if (username.length() < 3 || username.length() > 32) {
            throw new InvalidResetTargetException("用户名长度需 3-32 位");
        }
        String temp = tempPassword();
        String hashedTemp = encoder.encode(temp);
        Map<String, Object> res = tx.execute(status -> {
            jdbc.update("""
                    update password_reset_request
                       set status = 'handled', admin_note = '已按用户名直接重置并发放临时密码', handled_at = now()
                     where lower(username) = lower(?) and status = 'open'
                    """, username);
            ResetOutcome out = resetFor(adminId, username, temp, hashedTemp);
            if (audit != null) {
                // target_id 统一记录用户 UUID，与用户管理/封禁审计口径保持一致
                audit.record(adminId, "pwd.reset", "user", out.userId(),
                        "按用户名重置「" + out.body().get("username") + "」密码并生成一次性临时密码", null, null);
            }
            return out.body();
        });
        return res;
    }

    /** 原子抢占并处理一条找回申请 */
    @PostMapping("/{id}/reset")
    public Map<String, Object> resetRequest(@AuthenticationPrincipal UUID adminId, @PathVariable long id) {
        String temp = tempPassword();
        String hashedTemp = encoder.encode(temp);
        try {
            return tx.execute(status -> {
                List<Map<String, Object>> claimed = jdbc.queryForList("""
                        update password_reset_request
                           set status = 'handled', admin_note = '已重置并发放临时密码', handled_at = now()
                         where id = ? and status = 'open'
                        returning username
                        """, id);
                if (claimed.isEmpty()) {
                    throw new IllegalArgumentException("申请不存在或已处理");
                }
                String username = String.valueOf(claimed.getFirst().get("username"));
                ResetOutcome out = resetFor(adminId, username, temp, hashedTemp);
                if (audit != null) {
                    audit.record(adminId, "pwd.reset", "reset_request", String.valueOf(id),
                            "处理找回密码工单 #" + id + "（用户：" + out.body().get("username") + "）", null, null);
                }
                return out.body();
            });
        } catch (InvalidResetTargetException e) {
            tx.execute(status -> {
                int updated = jdbc.update("""
                        update password_reset_request
                           set status = 'rejected', admin_note = ?, handled_at = now()
                         where id = ? and status = 'open'
                        """, e.getMessage(), id);
                if (audit != null && updated > 0) {
                    audit.record(adminId, "pwd.reject", "reset_request", String.valueOf(id),
                            "系统自动驳回无效找回工单 #" + id + "：" + e.getMessage(),
                            null, Map.of("status", "rejected", "reason", e.getMessage()));
                }
                return null;
            });
            throw e;
        }
    }

    /** 驳回无效或恶意的找回密码工单 */
    @PostMapping("/{id}/reject")
    public Map<String, Object> reject(@AuthenticationPrincipal UUID adminId,
                                      @PathVariable long id,
                                      @RequestBody(required = false) RejectReq req) {
        String note = (req == null || req.note() == null || req.note().isBlank())
                ? "信息核验未通过，已驳回"
                : req.note().trim();
        if (note.length() > 300) {
            throw new IllegalArgumentException("驳回原因不能超过 300 字");
        }
        return tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    update password_reset_request
                       set status = 'rejected', admin_note = ?, handled_at = now()
                     where id = ? and status = 'open'
                    returning username
                    """, note, id);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("申请不存在或已处理");
            }
            String username = String.valueOf(rows.getFirst().get("username"));
            if (audit != null) {
                audit.record(adminId, "pwd.reject", "reset_request", String.valueOf(id),
                        "驳回找回密码工单 #" + id + "（账号：" + username + "）：" + note,
                        null, Map.of("status", "rejected", "note", note));
            }
            return Map.of("ok", true, "id", id, "status", "rejected");
        });
    }

    private ResetOutcome resetFor(UUID adminId, String username, String temp, String hashedTemp) {
        if (username.length() < 3 || username.length() > 32) {
            throw new InvalidResetTargetException("用户名长度需 3-32 位");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, username, role from profiles where lower(username) = lower(?)", username);
        if (rows.isEmpty()) {
            throw new InvalidResetTargetException("用户不存在");
        }
        Map<String, Object> target = rows.getFirst();
        if ("admin".equals(target.get("role"))) {
            throw new InvalidResetTargetException("不能通过后台接口重置管理员密码");
        }
        Object targetId = target.get("id");
        int updated = jdbc.update(
                "update profiles set password_hash = ?, token_version = coalesce(token_version, 0) + 1 where id = ? and coalesce(role, 'user') <> 'admin'",
                hashedTemp, targetId);
        if (updated != 1) {
            throw new InvalidResetTargetException("不能通过后台接口重置管理员密码");
        }
        jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null",
                targetId);
        log.info("管理员 {} 重置用户 {} 密码并作废其旧令牌", adminId, target.get("username"));
        return new ResetOutcome(String.valueOf(targetId),
                Map.of("ok", true, "username", target.get("username"), "password", temp));
    }

    private String tempPassword() {
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
