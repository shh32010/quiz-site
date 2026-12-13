package com.quiz.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * 邮箱归属验证：一次性令牌（存 SHA-256，24 小时有效）。
 * 新注册/修改邮箱只写 pending_email，验证成功后才替换 profiles.email。
 */
@Service
public class EmailVerificationService {

    private static final Logger log = LoggerFactory.getLogger(EmailVerificationService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_HOURS = 24;
    private static final int MAX_DAILY_EMAILS_PER_ADDRESS = 5;

    private record IssuedToken(String raw, String hash) {}

    private final JdbcTemplate jdbc;
    private final MailService mail;
    private final TransactionTemplate tx;
    private final Executor mailExecutor;

    public EmailVerificationService(JdbcTemplate jdbc, MailService mail) {
        this(jdbc, mail, null, Runnable::run);
    }

    @Autowired
    public EmailVerificationService(JdbcTemplate jdbc,
                                    MailService mail,
                                    @Nullable TransactionTemplate tx,
                                    @Qualifier("mailExecutor") Executor mailExecutor) {
        this.jdbc = jdbc;
        this.mail = mail;
        this.tx = tx;
        this.mailExecutor = mailExecutor;
    }

    /** 生成令牌并异步发送验证邮件；返回 false 表示冷却中或邮件服务未配置 */
    public boolean send(UUID profileId, String email, String nickname) {
        return dispatchVerification(profileId, email, nickname, false);
    }

    private boolean dispatchVerification(UUID profileId, String email, String nickname, boolean throwOnCooldown) {
        if (email == null || email.isBlank()) {
            return false;
        }
        String normEmail = email.trim().toLowerCase(Locale.ROOT);
        IssuedToken issued = inTx(() -> {
            // 按固定字典序同时锁定「用户」与「目标邮箱」，防止多账号向同一外部邮箱并发轰炸与互锁死锁
            String emailLockKey = "email_target:" + normEmail;
            String userLockKey = "email_verify:" + profileId;
            if (emailLockKey.compareTo(userLockKey) <= 0) {
                jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended('email_target:' || ?, 0))", normEmail);
                jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended('email_verify:' || ?, 0))", profileId.toString());
            } else {
                jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended('email_verify:' || ?, 0))", profileId.toString());
                jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended('email_target:' || ?, 0))", normEmail);
            }
            Integer recentByUser = jdbc.queryForObject("""
                    select count(*) from email_verification_token
                     where profile_id = ? and created_at > now() - interval '60 seconds'
                    """, Integer.class, profileId);
            Integer recentByEmail = jdbc.queryForObject("""
                    select count(*) from email_verification_token
                     where lower(email) = ? and created_at > now() - interval '60 seconds'
                    """, Integer.class, normEmail);
            if ((recentByUser != null && recentByUser > 0) || (recentByEmail != null && recentByEmail > 0)) {
                if (throwOnCooldown) {
                    throw new IllegalStateException("验证邮件发送过于频繁，请稍后再试");
                }
                return null;
            }
            Integer dailyByEmail = jdbc.queryForObject("""
                    select count(*) from email_verification_token
                     where lower(email) = ? and created_at > now() - interval '24 hours'
                    """, Integer.class, normEmail);
            if (dailyByEmail != null && dailyByEmail >= MAX_DAILY_EMAILS_PER_ADDRESS) {
                if (throwOnCooldown) {
                    throw new IllegalStateException("该邮箱今日验证邮件发送次数已达上限，请明天再试");
                }
                return null;
            }
            if (!mail.enabled()) {
                return null;
            }
            // 同一用户未使用的旧令牌作废（7 天前过期记录由 ExpiredDataCleanupTask 定时后台清理）
            jdbc.update("update email_verification_token set used_at = now() where profile_id = ? and used_at is null", profileId);

            String raw = newToken();
            String hash = sha256(raw);
            jdbc.update("""
                    insert into email_verification_token(profile_id, token_hash, email, expires_at)
                    values (?, ?, ?, now() + interval '%d hours')
                    """.formatted(TOKEN_HOURS), profileId, hash, normEmail);
            return new IssuedToken(raw, hash);
        });

        if (issued == null) {
            return false;
        }

        // SMTP 发信置于受管虚拟线程异步执行，不阻塞 HTTP 请求线程与数据库连接；失败时释放 60s 冷却锁
        mailExecutor.execute(() -> {
            boolean ok = false;
            try {
                ok = mail.sendVerificationLink(normEmail, nickname, issued.raw());
            } catch (Exception e) {
                log.warn("异步发送邮箱验证邮件异常: {}", e.getMessage());
            }
            if (!ok) {
                releaseTokenCooldown(issued.hash());
            }
        });
        return true;
    }

    private void releaseTokenCooldown(String tokenHash) {
        try {
            // 作废失败令牌并将冷却剩余窗口缩短为 10 秒（60s - 50s），兼顾快速重试与 SMTP 持续故障期的防穿透退避
            jdbc.update("""
                    update email_verification_token
                       set used_at = now(),
                           expires_at = now(),
                           created_at = now() - interval '50 seconds'
                     where token_hash = ?
                    """, tokenHash);
        } catch (Exception e) {
            log.warn("释放邮箱验证冷却记录失败: {}", e.getMessage());
        }
    }

    private <T> T inTx(Supplier<T> action) {
        if (tx == null) {
            return action.get();
        }
        return tx.execute(status -> action.get());
    }

    /** 作废当前用户未使用的验证令牌（解绑/撤回邮箱时调用） */
    @Transactional
    public void invalidate(UUID profileId) {
        jdbc.update("update email_verification_token set used_at = now() where profile_id = ? and used_at is null", profileId);
    }

    /** 当前用户重新发送验证邮件：优先 pending_email，其次是未验证的 email */
    public boolean sendForCurrent(UUID profileId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select username, email, pending_email, email_verified
                  from profiles where id = ?
                """, profileId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("用户不存在");
        }
        Map<String, Object> row = rows.get(0);
        String pending = row.get("pending_email") == null ? null : row.get("pending_email").toString();
        String email = row.get("email") == null ? null : row.get("email").toString();
        boolean verified = Boolean.TRUE.equals(row.get("email_verified"));

        String target = pending != null && !pending.isBlank()
                ? pending
                : (!verified ? email : null);
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("当前邮箱已验证或未设置邮箱");
        }

        String username = row.get("username") == null ? null : row.get("username").toString();
        return dispatchVerification(profileId, target, username, true);
    }

    /** 消费令牌并把邮箱写入 profiles；返回验证通过的邮箱 */
    @Transactional
    public String verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("缺少验证令牌");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                update email_verification_token
                   set used_at = now()
                 where token_hash = ? and used_at is null and expires_at > now()
                   and exists (select 1 from profiles p where p.id = email_verification_token.profile_id and not coalesce(p.disabled, false))
                returning profile_id, email
                """, sha256(rawToken.trim()));
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("验证链接无效或已过期");
        }

        UUID profileId = UUID.fromString(rows.get(0).get("profile_id").toString());
        String email = rows.get(0).get("email").toString();

        Integer taken = jdbc.queryForObject("""
                select count(*) from profiles
                 where lower(email) = lower(?) and email_verified and id <> ?
                """, Integer.class, email, profileId);
        if (taken != null && taken > 0) {
            throw new IllegalArgumentException("该邮箱已被其他账号使用");
        }

        try {
            // 令牌必须仍对应当前待验证邮箱；解绑/撤回后旧链接自动失效
            int updated = jdbc.update("""
                    update profiles
                       set email = ?, email_verified = true, pending_email = null
                     where id = ? and not coalesce(disabled, false) and (
                       lower(pending_email) = lower(?)
                       or (pending_email is null and lower(email) = lower(?) and not email_verified)
                     )
                    """, email, profileId, email, email);
            if (updated == 0) {
                throw new IllegalArgumentException("验证链接已失效（邮箱已变更），请重新发送");
            }
            // 清理其他账号上尚未验证的同一历史邮箱与待验证邮箱残留，防止遗留脏数据
            jdbc.update("""
                    update profiles
                       set email = case when not coalesce(email_verified, false) and lower(email) = lower(?) then null else email end,
                           pending_email = case when lower(pending_email) = lower(?) then null else pending_email end
                     where id <> ?
                       and (
                         (not coalesce(email_verified, false) and lower(email) = lower(?))
                         or lower(pending_email) = lower(?)
                       )
                    """, email, email, profileId, email, email);
        } catch (DataIntegrityViolationException e) {
            throw new IllegalArgumentException("该邮箱已被其他账号使用");
        }
        return email;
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
