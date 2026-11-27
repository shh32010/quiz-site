package com.quiz.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * 邮箱找回密码。
 * - POST /forgot：输入已验证邮箱，生成一次性令牌并异步发重置链接；始终返回 ok，避免暴露邮箱是否存在与时序侧信道
 * - POST /reset：令牌 + 新密码
 * 仅对已验证邮箱生效；邮件服务未配置或发送失败时自动幂等落 password_reset_request 由管理员兜底。
 */
@RestController
@RequestMapping("/api/auth")
public class PasswordResetController {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetController.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_MINUTES = 30;
    private static final int COOLDOWN_SECONDS = 60;

    private record IssuedToken(String raw, String hash) {}

    public record ForgotReq(String email) {}

    public record ResetReq(
            @NotBlank(message = "缺少令牌") String token,
            @NotBlank @Size(min = 6, max = 64, message = "密码需 6-64 位") String password) {}

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final MailService mail;
    private final PasswordEncoder encoder;
    private final TransactionTemplate tx;
    private final Executor mailExecutor;

    PasswordResetController(JdbcTemplate jdbc, UserRepository users,
                            MailService mail, PasswordEncoder encoder, Executor mailExecutor) {
        this(jdbc, users, mail, encoder, null, mailExecutor);
    }

    @Autowired
    public PasswordResetController(JdbcTemplate jdbc,
                                   UserRepository users,
                                   MailService mail,
                                   PasswordEncoder encoder,
                                   @Nullable TransactionTemplate tx,
                                   @Qualifier("mailExecutor") Executor mailExecutor) {
        this.jdbc = jdbc;
        this.users = users;
        this.mail = mail;
        this.encoder = encoder;
        this.tx = tx;
        this.mailExecutor = mailExecutor;
    }

    @PostMapping("/forgot")
    public Map<String, Object> forgot(@RequestBody ForgotReq req) {
        String email = req == null || req.email() == null ? "" : req.email().trim().toLowerCase(Locale.ROOT);
        // 格式不对、找不到用户或邮箱尚未验证归属时，统一返回 ok 且不刷后台工单
        if (!validEmail(email)) {
            return Map.of("ok", true);
        }
        List<User> matches = users.findByEmailIgnoreCase(email);
        if (matches.isEmpty()) {
            return Map.of("ok", true);
        }
        User u = matches.stream()
                .filter(x -> Boolean.TRUE.equals(x.getEmailVerified()) && !Boolean.TRUE.equals(x.getDisabled()))
                .findFirst()
                .orElse(null);
        if (u == null) {
            return Map.of("ok", true);
        }

        IssuedToken issued = inTx(() -> {
            // 用户级事务互斥锁，防止并发请求同时越过 60 秒冷却
            jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended('pwd_reset:' || ?, 0))",
                    u.getId().toString());
            Integer recent = jdbc.queryForObject("""
                    select count(*) from password_reset_token
                     where profile_id = ? and created_at > now() - interval '%d seconds'
                    """.formatted(COOLDOWN_SECONDS), Integer.class, u.getId());
            if (recent != null && recent > 0) {
                return null;
            }
            if (!mail.enabled()) {
                requestAdmin(u, email, "邮件服务未配置，系统自动转人工");
                return null;
            }
            String raw = newToken();
            String hash = sha256(raw);
            // 同一用户旧令牌作废
            jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", u.getId());
            jdbc.update("""
                    insert into password_reset_token(profile_id, token_hash, expires_at)
                    values (?, ?, now() + interval '%d minutes')
                    """.formatted(TOKEN_MINUTES), u.getId(), hash);
            return new IssuedToken(raw, hash);
        });

        if (issued != null) {
            User targetUser = u;
            mailExecutor.execute(() -> {
                boolean sent = false;
                try {
                    sent = mail.sendResetLink(email, targetUser.getUsername(), issued.raw());
                } catch (Exception e) {
                    log.warn("异步发送重置密码邮件异常: {}", e.getMessage());
                }
                if (!sent) {
                    releaseResetTokenCooldown(issued.hash());
                    try {
                        requestAdmin(targetUser, email, "邮件服务发送失败，系统自动转人工");
                    } catch (Exception ex) {
                        log.warn("写入找回密码人工兜底工单异常: {}", ex.getMessage());
                    }
                }
            });
        }
        return Map.of("ok", true);
    }

    @Transactional
    @PostMapping("/reset")
    public ResponseEntity<?> reset(@Valid @RequestBody ResetReq req) {
        if (PasswordPolicy.tooLong(req.password())) {
            return ResponseEntity.badRequest().body(Map.of("message", PasswordPolicy.tooLongMessage()));
        }
        // 原子消费令牌：并发请求只有一个能成功，且已停用账号不允许重置换发令牌
        List<Map<String, Object>> rows = jdbc.queryForList("""
                update password_reset_token
                   set used_at = now()
                 where token_hash = ? and used_at is null and expires_at > now()
                   and exists (select 1 from profiles p where p.id = password_reset_token.profile_id and not coalesce(p.disabled, false))
                returning profile_id
                """, sha256(req.token().trim()));
        if (rows.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("message", "链接无效或已过期，请重新申请"));
        }
        Object profileId = rows.get(0).get("profile_id");
        // 同时递增令牌版本：所有已登录设备强制下线
        jdbc.update("update profiles set password_hash = ?, token_version = coalesce(token_version, 0) + 1 where id = ?",
                encoder.encode(req.password()), profileId);
        // 其余未使用令牌及关联 open 人工申请单同步收口
        jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", profileId);
        jdbc.update("""
                update password_reset_request
                   set status = 'handled', admin_note = '用户已通过邮件链接自助重置', handled_at = now()
                 where lower(username) = (select lower(username) from profiles where id = ?) and status = 'open'
                """, profileId);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private void releaseResetTokenCooldown(String tokenHash) {
        try {
            jdbc.update("""
                    update password_reset_token
                       set used_at = now(),
                           expires_at = now(),
                           created_at = now() - interval '50 seconds'
                     where token_hash = ?
                    """, tokenHash);
        } catch (Exception e) {
            log.warn("释放密码重置邮件冷却记录失败: {}", e.getMessage());
        }
    }

    /** 转管理员人工处理；依赖 ux_prr_open_username 部分唯一索引实现无竞态幂等插入 */
    private void requestAdmin(User user, String contact, String note) {
        int inserted = jdbc.update("""
                insert into password_reset_request(username, contact, note)
                values (?, ?, ?)
                on conflict (lower(username)) where status = 'open' do nothing
                """, user.getUsername(), contact, note);
        if (inserted > 0) {
            log.warn("密码找回转管理员处理: {}", user.getUsername());
        }
    }

    private <T> T inTx(Supplier<T> action) {
        if (tx == null) {
            return action.get();
        }
        return tx.execute(status -> action.get());
    }

    private static boolean validEmail(String email) {
        return email.length() <= 128
                && email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
