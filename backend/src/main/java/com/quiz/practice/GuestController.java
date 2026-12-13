package com.quiz.practice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quiz.common.BoundedLocalLimiter;
import com.quiz.common.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 游客试做与知识点随堂自测判分：不落库、不进错题本。
 * 为防止匿名脚本通过本接口批量抓取全库答案与解析，施加按自然日（Asia/Shanghai）的去重题量限额：
 * - 未登录游客：按真实 IP 每日最多 20 道不同题（同题重做不重复扣额）
 * - 已登录普通用户（讲义随堂自测）：按用户 ID 每日最多 200 道不同题
 * - admin / unlimited 角色：免限
 */
@RestController
@RequestMapping("/api/guest")
public class GuestController {

    private static final Logger log = LoggerFactory.getLogger(GuestController.class);
    private static final int GUEST_DAILY_LIMIT = 20;
    private static final int USER_DAILY_LIMIT = 200;
    private static final int MAX_ANSWER_LENGTH = 10_000;
    private static final int LOCAL_FALLBACK_MAX_KEYS = 10_000;
    private static final Duration QUOTA_TTL = Duration.ofHours(25);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** 单次 RTT 原子完成：已存在放行 -> 检查容量上限 -> 写入题号并设置过期时间 */
    private static final DefaultRedisScript<Long> ACQUIRE_QUOTA_SCRIPT;

    static {
        ACQUIRE_QUOTA_SCRIPT = new DefaultRedisScript<>();
        ACQUIRE_QUOTA_SCRIPT.setResultType(Long.class);
        ACQUIRE_QUOTA_SCRIPT.setScriptText("""
                if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then return 1 end
                if redis.call('SCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
                redis.call('SADD', KEYS[1], ARGV[1])
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
                return 1
                """);
    }

    public record Req(Integer questionId, String answer) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final StringRedisTemplate redis;

    /** Redis 不可用时的进程内有界兜底限流表，按自然日自动清理且保护已达上限键 */
    private final BoundedLocalLimiter.BoundedDailySetLimiter localFallback;

    @Autowired
    public GuestController(JdbcTemplate jdbc, ObjectMapper om, StringRedisTemplate redis) {
        this(jdbc, om, redis, LOCAL_FALLBACK_MAX_KEYS);
    }

    GuestController(JdbcTemplate jdbc, ObjectMapper om, StringRedisTemplate redis, int localFallbackMaxKeys) {
        this.jdbc = jdbc;
        this.om = om;
        this.redis = redis;
        this.localFallback = new BoundedLocalLimiter.BoundedDailySetLimiter(localFallbackMaxKeys);
    }

    @PostMapping("/answer")
    @SuppressWarnings("unchecked")
    public ResponseEntity<?> answer(@AuthenticationPrincipal UUID uid,
                                    @RequestBody Req req,
                                    HttpServletRequest request) {
        if (req == null || req.questionId() == null) {
            throw new IllegalArgumentException("questionId 必填");
        }
        String answer = req.answer() == null ? "" : req.answer();
        if (answer.isBlank()) {
            throw new IllegalArgumentException("请先作答后再提交");
        }
        if (answer.length() > MAX_ANSWER_LENGTH) {
            throw new IllegalArgumentException("答案过长");
        }

        // 先校验题目存在且处于可练习状态，避免无效题号白白消耗每日额度
        List<Map<String, Object>> qRows = jdbc.queryForList(
                "select qc_grade from t_question where id = ? and not deleted and review_status = 'ok'",
                req.questionId());
        if (qRows.isEmpty()) {
            throw new IllegalArgumentException("题目不存在或已下架");
        }
        Object rawQuality = qRows.getFirst().get("qc_grade");

        // 分级日配额拦截（放在 judge_answer 之前，防止刷题库答案）
        String limitErr = checkDailyQuota(uid, req.questionId(), request);
        if (limitErr != null) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", limitErr));
        }

        String json = jdbc.queryForObject("select judge_answer(?, ?)::text",
                String.class, req.questionId(), answer);
        try {
            Map<String, Object> result = om.readValue(json, Map.class);
            result.put("qcGrade", rawQuality == null ? "" : rawQuality.toString());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            throw new IllegalStateException("判分失败");
        }
    }

    /** 校验并记入当日去重题量；通过返回 null，超限返回提示文案 */
    private String checkDailyQuota(UUID uid, int questionId, HttpServletRequest request) {
        String day = LocalDate.now(SHANGHAI).toString().replace("-", "");
        if (uid != null) {
            if (isUnlimitedOrAdmin(uid)) {
                return null;
            }
            // 与正式刷题共用每日 200 题总上限，防止两套接口叠加至 400+ 题
            Integer practiceUsed = jdbc.queryForObject("""
                    select count(distinct question_id)
                      from practice_answer
                     where user_id = ?
                       and question_id <> ?
                       and answered_at >= date_trunc('day', now() at time zone 'Asia/Shanghai') at time zone 'Asia/Shanghai'
                       and answered_at <  (date_trunc('day', now() at time zone 'Asia/Shanghai') + interval '1 day') at time zone 'Asia/Shanghai'
                    """, Integer.class, uid, questionId);
            int remaining = Math.max(0, USER_DAILY_LIMIT - (practiceUsed == null ? 0 : practiceUsed));
            if (remaining <= 0) {
                return "今日自测已达 200 题上限，明天再来";
            }
            String key = "quiz:guest:u:" + uid + ":" + day;
            return tryAcquire(key, day, questionId, remaining)
                    ? null
                    : "今日自测已达 200 题上限，明天再来";
        }
        String ip = clientIp(request);
        String key = "quiz:guest:ip:" + ip + ":" + day;
        return tryAcquire(key, day, questionId, GUEST_DAILY_LIMIT)
                ? null
                : "游客今日试做已达 20 题上限，登录后可继续练习";
    }

    /** 优先复用 JwtAuthFilter 注入的权限集合，省去每次随堂自测重复查 profiles 表 */
    private boolean isUnlimitedOrAdmin(UUID uid) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && uid.equals(auth.getPrincipal())
                && auth.getAuthorities() != null && !auth.getAuthorities().isEmpty()) {
            return auth.getAuthorities().stream()
                    .map(GrantedAuthority::getAuthority)
                    .anyMatch(a -> "ROLE_ADMIN".equals(a) || "ROLE_UNLIMITED".equals(a));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select role from profiles where id = ?", uid);
        Object role = rows.isEmpty() ? null : rows.getFirst().get("role");
        return "admin".equals(role) || "unlimited".equals(role);
    }

    /** 使用 Redis Lua 脚本原子登记去重题号；Redis 异常自动降级本地有界表 */
    private boolean tryAcquire(String key, String day, int questionId, int limit) {
        if (redis != null) {
            try {
                Long res = redis.execute(
                        ACQUIRE_QUOTA_SCRIPT,
                        List.of(key),
                        String.valueOf(questionId),
                        String.valueOf(limit),
                        String.valueOf(QUOTA_TTL.toSeconds())
                );
                return Long.valueOf(1L).equals(res);
            } catch (Exception e) {
                log.warn("Redis 游客限流异常，降级为本地内存限流: {}", e.getMessage());
            }
        }
        return localFallback.tryAcquire(key, day, questionId, limit);
    }

    /** 仅当请求来自本机环回代理时采信 X-Real-IP，直连时固定取底层 remoteAddr */
    private static String clientIp(HttpServletRequest request) {
        return ClientIpResolver.resolve(request, "unknown");
    }
}
