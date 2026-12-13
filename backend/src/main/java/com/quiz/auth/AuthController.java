package com.quiz.auth;

import com.quiz.common.BoundedLocalLimiter;
import com.quiz.common.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 注册 / 登录 / 当前用户 / 绑定邮箱。
 * 登录标识支持用户名或邮箱（含 @ 时按邮箱查）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    public record RegisterReq(
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9_]{3,32}$", message = "用户名需 3-32 位字母数字下划线") String username,
            @NotBlank @Size(min = 6, max = 64, message = "密码需 6-64 位") String password,
            @Email(message = "邮箱格式不正确") @Size(max = 128, message = "邮箱过长") String email) {}

    public record LoginReq(@NotBlank String username, @NotBlank String password) {}

    public record BindEmailReq(
            @NotBlank(message = "请输入当前密码") String password,
            @Email(message = "邮箱格式不正确") @Size(max = 128, message = "邮箱过长") String email) {}

    public record ChangePasswordReq(
            @NotBlank(message = "请输入当前密码") String oldPassword,
            @NotBlank @Size(min = 6, max = 64, message = "新密码需 6-64 位") String newPassword) {}

    private static final int MAX_IP_IDENTIFIER_FAILURES = 5;
    private static final int MAX_GLOBAL_ACCOUNT_FAILURES = 25;
    private static final int MAX_REGISTER_PER_IP_HOUR = 10;
    private static final Duration LOGIN_LOCK_TTL = Duration.ofMinutes(15);
    private static final Duration REGISTER_LIMIT_TTL = Duration.ofHours(1);
    private static final int LOCAL_FAIL_MAX_KEYS = 5_000;
    private static final String FALLBACK_DUMMY_BCRYPT =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoOHiZ/0x5J4nN9vH1t1J9g1k7tX8Z3K6u";

    private static final DefaultRedisScript<Long> INCR_FAIL_SCRIPT;
    private static final DefaultRedisScript<Long> ACQUIRE_REGISTER_SCRIPT;

    static {
        INCR_FAIL_SCRIPT = new DefaultRedisScript<>();
        INCR_FAIL_SCRIPT.setResultType(Long.class);
        INCR_FAIL_SCRIPT.setScriptText("""
                local c = redis.call('INCR', KEYS[1])
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))
                return c
                """);

        ACQUIRE_REGISTER_SCRIPT = new DefaultRedisScript<>();
        ACQUIRE_REGISTER_SCRIPT.setResultType(Long.class);
        ACQUIRE_REGISTER_SCRIPT.setScriptText("""
                local c = tonumber(redis.call('GET', KEYS[1]) or '0')
                if c >= tonumber(ARGV[1]) then return 0 end
                c = redis.call('INCR', KEYS[1])
                if c == 1 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2])) end
                return 1
                """);
    }

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final EmailVerificationService verification;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final String dummyPasswordHash;
    private final BoundedLocalLimiter.BoundedExpiringCounter localFailFallback;
    private final BoundedLocalLimiter.BoundedExpiringCounter localRegisterFallback;

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt,
                          org.springframework.jdbc.core.JdbcTemplate jdbc,
                          EmailVerificationService verification) {
        this(users, encoder, jwt, jdbc, verification, null, null, LOCAL_FAIL_MAX_KEYS);
    }

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt,
                          org.springframework.jdbc.core.JdbcTemplate jdbc,
                          EmailVerificationService verification,
                          @Nullable StringRedisTemplate redis) {
        this(users, encoder, jwt, jdbc, verification, redis, null, LOCAL_FAIL_MAX_KEYS);
    }

    @Autowired
    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt,
                          org.springframework.jdbc.core.JdbcTemplate jdbc,
                          EmailVerificationService verification,
                          @Nullable StringRedisTemplate redis,
                          @Nullable TransactionTemplate tx) {
        this(users, encoder, jwt, jdbc, verification, redis, tx, LOCAL_FAIL_MAX_KEYS);
    }

    AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt,
                   org.springframework.jdbc.core.JdbcTemplate jdbc,
                   EmailVerificationService verification,
                   @Nullable StringRedisTemplate redis,
                   @Nullable TransactionTemplate tx,
                   int localFallbackMaxKeys) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
        this.jdbc = jdbc;
        this.verification = verification;
        this.redis = redis;
        this.tx = tx;
        this.localFailFallback = new BoundedLocalLimiter.BoundedExpiringCounter(localFallbackMaxKeys, LOGIN_LOCK_TTL);
        this.localRegisterFallback = new BoundedLocalLimiter.BoundedExpiringCounter(localFallbackMaxKeys, REGISTER_LIMIT_TTL);
        String encoded = encoder.encode("dummy-" + UUID.randomUUID());
        this.dummyPasswordHash = (encoded == null || encoded.isBlank()) ? FALLBACK_DUMMY_BCRYPT : encoded;
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterReq req, HttpServletRequest request) {
        if (PasswordPolicy.tooLong(req.password())) {
            return ResponseEntity.badRequest().body(Map.of("message", PasswordPolicy.tooLongMessage()));
        }
        if (!tryAcquireRegisterQuota(clientIp(request))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", "当前网络注册过于频繁，请 1 小时后再试"));
        }
        if (users.existsByUsernameIgnoreCase(req.username())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "用户名已被占用"));
        }
        String email = normalizeEmail(req.email());
        // 未验证邮箱允许重复（QQ 等收不到验证邮件时仍可注册）；只拦截已验证邮箱
        if (email != null && users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue(email).isPresent()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "邮箱已被使用"));
        }
        User u = new User();
        u.setId(UUID.randomUUID());
        u.setUsername(req.username());
        u.setEmail(email);
        u.setEmailVerified(false);
        u.setPendingEmail(null);
        u.setNickname(req.username());
        u.setRole("user");
        u.setPasswordHash(encoder.encode(req.password()));
        u.setCreatedAt(OffsetDateTime.now());
        try {
            users.save(u);
        } catch (DataIntegrityViolationException e) {
            // 并发注册同名/同邮箱时由唯一索引兜底
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "用户名或邮箱已被占用"));
        }
        recordLogin(u.getId(), request);
        boolean verificationSent = email != null && verification.send(u.getId(), email, u.getUsername());
        return ResponseEntity.ok(Map.of(
                "token", jwt.issue(u),
                "username", u.getUsername(),
                "role", u.getRole(),
                "emailVerificationSent", verificationSent));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginReq req, HttpServletRequest request) {
        // 超长密码不进入 BCrypt.matches，统一按凭据错误返回，避免暴露长度策略
        if (PasswordPolicy.tooLong(req.password())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户名/邮箱或密码错误"));
        }
        String identifier = req.username().trim();
        String ip = clientIp(request);
        // 主冷却维度绑定「客户端 IP + 目标标识」（5 次/15m）：阻断单 IP 猜解，同时防止攻击者跨网恶意锁死他人正常 IP 登录
        String ipIdLockKey = loginFailKey("ip_id:" + ip + ":" + identifier.toLowerCase(Locale.ROOT));
        if (isLoginLocked(ipIdLockKey, MAX_IP_IDENTIFIER_FAILURES)) {
            // 存在与不存在的标识均在第 6 次进入此分支，无账号存在性枚举差异，且免跑 BCrypt 保护 CPU
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", "登录尝试过于频繁，请 15 分钟后再试"));
        }

        User u;
        if (identifier.contains("@")) {
            // 邮箱可能被多个未验证账号重复占用：优先已验证账号；多个未验证账号时要求改用用户名
            var matches = users.findByEmailIgnoreCase(identifier);
            u = matches.stream()
                    .filter(x -> Boolean.TRUE.equals(x.getEmailVerified()))
                    .findFirst()
                    .orElse(matches.size() == 1 ? matches.get(0) : null);
        } else {
            u = users.findByUsernameIgnoreCase(identifier).orElse(null);
        }
        // 二级全局防分布式代理池兜底（25 次/15m）
        String globalAcctKey = u == null ? null : loginFailKey("uid:" + u.getId());
        boolean globalLocked = globalAcctKey != null && isLoginLocked(globalAcctKey, MAX_GLOBAL_ACCOUNT_FAILURES);

        // 账号不存在、无哈希或全局冷却时统一对比随机静态 BCrypt 哈希，消除账号枚举时序侧信道
        String targetHash = (!globalLocked && u != null && u.getPasswordHash() != null)
                ? u.getPasswordHash()
                : dummyPasswordHash;
        boolean matched = encoder.matches(req.password(), targetHash);

        if (globalLocked) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", "登录尝试过于频繁，请 15 分钟后再试"));
        }
        if (u == null || u.getPasswordHash() == null || !matched) {
            recordLoginFailure(ipIdLockKey, MAX_IP_IDENTIFIER_FAILURES);
            if (globalAcctKey != null) {
                recordLoginFailure(globalAcctKey, MAX_GLOBAL_ACCOUNT_FAILURES);
            }
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户名/邮箱或密码错误"));
        }
        // 在完成 BCrypt 比对后再检查停用状态，避免提前短路暴露账号存在性时序差异
        if (Boolean.TRUE.equals(u.getDisabled())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "该账号已被停用，如有疑问请联系管理员"));
        }
        clearLoginFailure(ipIdLockKey);
        if (globalAcctKey != null) {
            clearLoginFailure(globalAcctKey);
        }
        recordLogin(u.getId(), request);
        return ResponseEntity.ok(Map.of("token", jwt.issue(u), "username", u.getUsername(), "role", u.getRole()));
    }

    @GetMapping("/me")
    public ResponseEntity<?> me(@AuthenticationPrincipal UUID uid) {
        if (uid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "未登录"));
        }
        return users.findById(uid)
                .<ResponseEntity<?>>map(u -> ResponseEntity.ok(Map.of(
                        "id", u.getId(), "username", u.getUsername(),
                        "nickname", u.getNickname() == null ? "" : u.getNickname(),
                        "email", u.getEmail() == null ? "" : u.getEmail(),
                        "emailVerified", Boolean.TRUE.equals(u.getEmailVerified()),
                        "pendingEmail", u.getPendingEmail() == null ? "" : u.getPendingEmail(),
                        "role", u.getRole())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户不存在")));
    }

    /** 绑定/修改邮箱（需当前密码确认）；传空邮箱表示解绑。全程使用定向列 SQL 更新，防止 JPA 全列覆写竞态 */
    @PostMapping("/email")
    public ResponseEntity<?> bindEmail(@AuthenticationPrincipal UUID uid, @Valid @RequestBody BindEmailReq req) {
        if (uid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "未登录"));
        }
        User u = users.findById(uid).orElse(null);
        if (u == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户不存在"));
        }
        String expectedHash = u.getPasswordHash();
        ResponseEntity<?> pwErr = verifyCurrentPassword(uid, req.password(), expectedHash);
        if (pwErr != null) {
            return pwErr;
        }
        String email = normalizeEmail(req.email());
        if (email == null) {
            // 解绑：短事务内定向清邮箱与待验证状态，并作废未使用的验证/重置令牌
            try {
                Boolean ok = inTx(() -> {
                    int updated = jdbc.update("""
                            update profiles
                               set email = null, email_verified = false, pending_email = null
                             where id = ? and password_hash = ? and not coalesce(disabled, false)
                            """, uid, expectedHash);
                    if (updated == 0) {
                        return false;
                    }
                    verification.invalidate(uid);
                    jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", uid);
                    return true;
                });
                if (!Boolean.TRUE.equals(ok)) {
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "账号状态已变更，请重新登录后再试"));
                }
            } catch (DataIntegrityViolationException e) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "邮箱已被使用"));
            }
            return ResponseEntity.ok(Map.of(
                    "ok", true, "email", "", "emailVerified", false,
                    "pendingEmail", "", "mailSent", false));
        }

        // 已绑定且已验证的同一邮箱：清掉待验证状态，避免旧令牌继续生效
        if (email.equalsIgnoreCase(u.getEmail() == null ? "" : u.getEmail())
                && Boolean.TRUE.equals(u.getEmailVerified())) {
            Boolean ok = inTx(() -> {
                int updated = jdbc.update("""
                        update profiles
                           set pending_email = null
                         where id = ? and password_hash = ? and not coalesce(disabled, false)
                        """, uid, expectedHash);
                if (updated == 0) {
                    return false;
                }
                verification.invalidate(uid);
                return true;
            });
            if (!Boolean.TRUE.equals(ok)) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "账号状态已变更，请重新登录后再试"));
            }
            return ResponseEntity.ok(Map.of(
                    "ok", true, "email", email, "emailVerified", true,
                    "pendingEmail", "", "mailSent", false));
        }

        // 只拦截已验证邮箱；未验证邮箱允许真实持有人通过验证接管
        User other = users.findFirstByEmailIgnoreCaseAndEmailVerifiedTrue(email).orElse(null);
        if (other != null && !other.getId().equals(uid)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "邮箱已被使用"));
        }

        // 新邮箱先写 pending_email，验证通过后才替换 email，并同步作废残留重置令牌
        try {
            Boolean ok = inTx(() -> {
                int updated = jdbc.update("""
                        update profiles
                           set pending_email = ?
                         where id = ? and password_hash = ? and not coalesce(disabled, false)
                        """, email, uid, expectedHash);
                if (updated == 0) {
                    return false;
                }
                jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", uid);
                return true;
            });
            if (!Boolean.TRUE.equals(ok)) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "账号状态已变更，请重新登录后再试"));
            }
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "邮箱已被使用"));
        }
        boolean sent = verification.send(uid, email, u.getUsername());
        return ResponseEntity.ok(Map.of(
                "ok", true,
                "email", u.getEmail() == null ? "" : u.getEmail(),
                "emailVerified", Boolean.TRUE.equals(u.getEmailVerified()),
                "pendingEmail", email,
                "mailSent", sent));
    }

    /** 修改密码（BCrypt 校验与哈希移出事务外，数据库原子递增 token_version）；成功后作废所有未使用的重置令牌 */
    @PostMapping("/password")
    public ResponseEntity<?> changePassword(@AuthenticationPrincipal UUID uid,
                                            @Valid @RequestBody ChangePasswordReq req) {
        if (uid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "未登录"));
        }
        User u = users.findById(uid).orElse(null);
        if (u == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户不存在"));
        }
        String expectedHash = u.getPasswordHash();
        ResponseEntity<?> pwErr = verifyCurrentPassword(uid, req.oldPassword(), expectedHash);
        if (pwErr != null) {
            return pwErr;
        }
        if (PasswordPolicy.tooLong(req.newPassword())) {
            return ResponseEntity.badRequest().body(Map.of("message", PasswordPolicy.tooLongMessage()));
        }
        if (encoder.matches(req.newPassword(), expectedHash)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "新密码不能与当前密码相同"));
        }
        String hash = encoder.encode(req.newPassword());

        List<Map<String, Object>> updated = inTx(() -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    update profiles
                       set password_hash = ?,
                           token_version = coalesce(token_version, 0) + 1
                     where id = ? and password_hash = ? and not coalesce(disabled, false)
                    returning token_version as "tokenVersion", username, role
                    """, hash, uid, expectedHash);
            if (rows.isEmpty()) {
                return List.of();
            }
            jdbc.update("update password_reset_token set used_at = now() where profile_id = ? and used_at is null", uid);
            return rows;
        });
        if (updated == null || updated.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "账号状态已变更，请重新登录后再试"));
        }
        Map<String, Object> row = updated.getFirst();
        int newVersion = row.get("tokenVersion") instanceof Number n ? n.intValue() : 1;
        String username = row.get("username") == null ? u.getUsername() : row.get("username").toString();
        String role = row.get("role") == null ? u.getRole() : row.get("role").toString();
        // 当前会话按数据库原子返回的新版本换发 token，其他设备及并发改密旧 token 立即失效
        String newToken = jwt.issue(u.getId(), username, role, newVersion);
        return ResponseEntity.ok(Map.of("ok", true, "token", newToken));
    }

    /** 校验敏感操作原密码并接入失败锁定，防止已登录凭证下的原密码暴力枚举 */
    private ResponseEntity<?> verifyCurrentPassword(UUID uid, String rawPassword, String expectedHash) {
        String pwdLockKey = scopedKey("quiz:auth:pwdcheck:", uid.toString());
        if (isLoginLocked(pwdLockKey, MAX_IP_IDENTIFIER_FAILURES)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", "当前密码错误次数过多，请 15 分钟后再试"));
        }
        if (PasswordPolicy.tooLong(rawPassword)
                || expectedHash == null
                || !encoder.matches(rawPassword, expectedHash)) {
            recordLoginFailure(pwdLockKey, MAX_IP_IDENTIFIER_FAILURES);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "当前密码错误"));
        }
        clearLoginFailure(pwdLockKey);
        return null;
    }

    private <T> T inTx(Supplier<T> action) {
        if (tx == null) {
            return action.get();
        }
        return tx.execute(status -> action.get());
    }

    /** 登录/注册成功后记录最近 IP 与时间；记录失败不影响主流程 */
    private void recordLogin(UUID uid, HttpServletRequest request) {
        try {
            jdbc.update("update profiles set last_ip = ?, last_login_at = now() where id = ?",
                    clientIp(request), uid);
        } catch (Exception e) {
            log.warn("记录登录 IP 失败: {}", e.getMessage());
        }
    }

    /** 仅当请求来自本机 Nginx 环回代理时才采信 X-Real-IP，直连请求直接取连接地址 */
    private static String clientIp(HttpServletRequest request) {
        return ClientIpResolver.resolve(request, "");
    }

    private boolean tryAcquireRegisterQuota(String ip) {
        String key = scopedKey("quiz:auth:reg:", ip == null ? "" : ip);
        if (redis != null) {
            try {
                Long res = redis.execute(
                        ACQUIRE_REGISTER_SCRIPT,
                        List.of(key),
                        String.valueOf(MAX_REGISTER_PER_IP_HOUR),
                        String.valueOf(REGISTER_LIMIT_TTL.toSeconds())
                );
                if (res != null) {
                    return Long.valueOf(1L).equals(res);
                }
            } catch (Exception e) {
                log.warn("写入 Redis 注册频控异常，降级为本地内存: {}", e.getMessage());
            }
        }
        return localRegisterFallback.tryAcquire(key, MAX_REGISTER_PER_IP_HOUR);
    }

    private boolean isLoginLocked(String key, int threshold) {
        if (redis != null) {
            try {
                String val = redis.opsForValue().get(key);
                return val != null && Long.parseLong(val) >= threshold;
            } catch (Exception e) {
                log.warn("读取 Redis 登录失败计数异常，降级为本地内存: {}", e.getMessage());
            }
        }
        return localFailFallback.isAtLeast(key, threshold);
    }

    private void recordLoginFailure(String key, int lockThreshold) {
        if (redis != null) {
            try {
                redis.execute(INCR_FAIL_SCRIPT, List.of(key), String.valueOf(LOGIN_LOCK_TTL.toSeconds()));
                return;
            } catch (Exception e) {
                log.warn("写入 Redis 登录失败计数异常，降级为本地内存: {}", e.getMessage());
            }
        }
        localFailFallback.increment(key, lockThreshold);
    }

    private void clearLoginFailure(String key) {
        localFailFallback.remove(key);
        if (redis != null) {
            try {
                redis.delete(key);
            } catch (Exception e) {
                log.debug("清理 Redis 登录失败计数异常: {}", e.getMessage());
            }
        }
    }

    private static String loginFailKey(String raw) {
        return scopedKey("quiz:auth:fail:", raw);
    }

    private static String scopedKey(String prefix, String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return prefix + HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String normalizeEmail(String email) {
        if (email == null) {
            return null;
        }
        String e = email.trim().toLowerCase(Locale.ROOT);
        return e.isEmpty() ? null : e;
    }
}
