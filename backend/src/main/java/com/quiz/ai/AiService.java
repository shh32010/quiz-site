package com.quiz.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quiz.common.BoundedLocalLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * AI 答疑：单题讲解 / 引导式思考 / 变式题 / 错题周报。
 * - explain 与 variant 强制校验用户已作答或已在错题本中，防止未作答套取标准答案与官方解析
 * - guide（引导式思考）允许未作答调用，缓存键使用 guide_v2，且 Prompt 仅含题干与选项（不含官方解析与答案）
 * - 命中缓存不调模型、不占 50 次生成配额，但对普通用户施加每日 200 道不同题的防爬读取上限
 * - 外部 HTTP 调用置于事务外，上游失败自动退还当日 1 次配额，并通过 SingleFlight 合并同题同模式并发生成
 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Duration WEEKLY_CACHE_TTL = Duration.ofHours(6);
    private static final Duration READ_QUOTA_TTL = Duration.ofHours(25);
    private static final int DAILY_READ_DISTINCT_LIMIT = 200;
    private static final int LOCAL_FALLBACK_MAX_KEYS = 5_000;

    private static final DefaultRedisScript<Long> ACQUIRE_READ_SCRIPT;

    static {
        ACQUIRE_READ_SCRIPT = new DefaultRedisScript<>();
        ACQUIRE_READ_SCRIPT.setResultType(Long.class);
        ACQUIRE_READ_SCRIPT.setScriptText("""
                if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then return 1 end
                if redis.call('SCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
                redis.call('SADD', KEYS[1], ARGV[1])
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
                return 1
                """);
    }

    private record FlightOutcome(String content, boolean cached) {}

    /** 标识 Leader 在进入公共模型调用前因自身配额耗尽等原因退出，Follower 应自动接棒而不受其影响 */
    private static final class LeaderPreCallException extends RuntimeException {
        LeaderPreCallException(RuntimeException cause) {
            super(cause);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper om;
    private final StringRedisTemplate redis;
    private final RestClient client;
    private final String apiKey;
    private final String model;
    private final int dailyGlobalLimit;

    private final BoundedLocalLimiter.BoundedDailySetLimiter localReadFallback;
    private final ConcurrentHashMap<String, CompletableFuture<String>> inflight = new ConcurrentHashMap<>();

    public AiService(JdbcTemplate jdbc,
                     TransactionTemplate tx,
                     ObjectMapper om,
                     StringRedisTemplate redis,
                     @Value("${quiz.ai.base-url:https://api.deepseek.com}") String baseUrl,
                     @Value("${quiz.ai.key:}") String apiKey,
                     @Value("${quiz.ai.model:deepseek-chat}") String model) {
        this(jdbc, tx, om, redis, baseUrl, apiKey, model, 2000, LOCAL_FALLBACK_MAX_KEYS);
    }

    @Autowired
    public AiService(JdbcTemplate jdbc,
                     TransactionTemplate tx,
                     ObjectMapper om,
                     StringRedisTemplate redis,
                     @Value("${quiz.ai.base-url:https://api.deepseek.com}") String baseUrl,
                     @Value("${quiz.ai.key:}") String apiKey,
                     @Value("${quiz.ai.model:deepseek-chat}") String model,
                     @Value("${quiz.ai.daily-global-limit:2000}") int dailyGlobalLimit) {
        this(jdbc, tx, om, redis, baseUrl, apiKey, model, dailyGlobalLimit, LOCAL_FALLBACK_MAX_KEYS);
    }

    AiService(JdbcTemplate jdbc,
              TransactionTemplate tx,
              ObjectMapper om,
              StringRedisTemplate redis,
              String baseUrl,
              String apiKey,
              String model,
              int dailyGlobalLimit,
              int localReadMaxKeys) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.om = om;
        this.redis = redis;
        this.apiKey = apiKey;
        this.model = model;
        this.dailyGlobalLimit = dailyGlobalLimit;
        this.localReadFallback = new BoundedLocalLimiter.BoundedDailySetLimiter(localReadMaxKeys);

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(60000);
        this.client = RestClient.builder()
                .requestFactory(factory)
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + (apiKey == null ? "" : apiKey))
                .defaultHeader("Content-Type", "application/json")
                .build();
    }

    private static final String SYS_EXPLAIN = """
            你是江苏专转本（计算机专业大类）的答疑老师。
            基于题目与官方解析，用简洁中文讲清考点、解题思路与易错点。不要发散。
            """;
    private static final String SYS_GUIDE = """
            你是江苏专转本（计算机专业大类）的引导式答疑老师。
            仅根据题干与选项提示考查的知识点与排查思路，**严禁直接说出正确选项字母、判断对错或填空标准答案**，用简短提问引导学生自己推导。
            """;

    public Map<String, Object> explain(UUID uid, int questionId, String mode) {
        boolean isGuide = "guide".equals(mode);
        // 引导模式使用独立缓存键 guide_v2，隔离早期曾传入官方解析的历史 guide 缓存
        String cacheMode = isGuide ? "guide_v2" : "explain";
        String role = queryUserRole(uid);

        if (!isGuide) {
            requireAnsweredOrWrong(uid, questionId, role, "请先作答本题后再查看 AI 讲解");
        }
        enforceDailyReadLimit(uid, questionId, role);

        // 1) 缓存命中直接返回（关联校验题目未软删且 review_status='ok'，无事务、不占 50 次生成配额）
        Map<String, Object> firstHit = readExplainCache(questionId, cacheMode);
        if (firstHit != null) {
            return firstHit;
        }

        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("AI 答疑未配置密钥");
        }

        AtomicReference<String> fingerprintRef = new AtomicReference<>();
        FlightOutcome outcome = executeSingleFlight(
                questionId + ":" + cacheMode,
                uid,
                () -> {
                    Map<String, Object> lateHit = readExplainCache(questionId, cacheMode);
                    return lateHit == null ? null : String.valueOf(lateHit.get("content"));
                },
                () -> tx.execute(status -> {
                    Map<String, Object> q = loadQuestionSnapshot(questionId, !isGuide, false);
                    if (q == null) {
                        throw new IllegalArgumentException("题目不存在或已下架");
                    }
                    fingerprintRef.set(questionFingerprint(q, !isGuide, false));
                    takeQuotaInTx(uid);
                    String base = "题干：\n" + q.get("stem")
                            + "\n\n选项：\n" + (q.get("option_json") == null ? "（无）" : q.get("option_json"));
                    if (isGuide) {
                        return base;
                    }
                    return base + "\n\n官方解析：\n" + (q.get("analysis") == null ? "（无）" : q.get("analysis"));
                }),
                isGuide ? SYS_GUIDE : SYS_EXPLAIN,
                (content, usedModel) -> {
                    Map<String, Object> latest = loadQuestionSnapshot(questionId, !isGuide, false);
                    String expectedFp = fingerprintRef.get();
                    if (latest == null || expectedFp == null
                            || !expectedFp.equals(questionFingerprint(latest, !isGuide, false))) {
                        log.warn("题目在 AI 生成期间已变更或下架，跳过写入缓存 [questionId={}, mode={}]", questionId, cacheMode);
                        return;
                    }
                    jdbc.update("""
                            insert into ai_explain_cache (question_id, mode, answer_md, model)
                            values (?,?,?,?)
                            on conflict (question_id, mode) do update set answer_md = excluded.answer_md, model = excluded.model
                            """, questionId, cacheMode, content, usedModel);
                }
        );

        return Map.of("content", outcome.content(), "cached", outcome.cached(), "model", model);
    }

    private Map<String, Object> readExplainCache(int questionId, String cacheMode) {
        List<Map<String, Object>> hit = jdbc.queryForList("""
                select c.answer_md, c.model
                  from ai_explain_cache c
                  join t_question q on q.id = c.question_id
                 where c.question_id = ? and c.mode = ?
                   and not q.deleted and q.review_status = 'ok'
                """, questionId, cacheMode);
        if (hit.isEmpty()) {
            return null;
        }
        Object cachedContent = hit.getFirst().get("answer_md");
        Object cachedModel = hit.getFirst().get("model");
        return Map.of(
                "content", cachedContent == null ? "" : cachedContent,
                "cached", true,
                "model", cachedModel == null ? model : cachedModel
        );
    }

    private static final String SYS_VARIANT = """
            你是江苏专转本（计算机专业大类）的命题老师。
            基于给定题目出一道**同考点变式题**：改变数字/情境/表述，但考查知识点相同，难度相当。
            只输出一个 JSON 对象（不要 markdown）：
            {"stem":"题干","options":{"A":"...","B":"...","C":"...","D":"..."},"answer":"A","explanation":"一句解析"}
            判断题 options 留空、answer 用「对」或「错」；填空题 options 留空、answer 填答案文本。
            """;

    /** 举一反三：生成同考点变式题（需已作答，按题目缓存，外部模型调用在事务外） */
    public Map<String, Object> variant(UUID uid, int questionId) {
        String role = queryUserRole(uid);
        requireAnsweredOrWrong(uid, questionId, role, "请先作答本题后再生成变式题");
        enforceDailyReadLimit(uid, questionId, role);

        String firstHit = readVariantCache(questionId);
        if (firstHit != null) {
            return Map.of("content", firstHit, "cached", true);
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("AI 未配置密钥");
        }

        AtomicReference<String> fingerprintRef = new AtomicReference<>();
        FlightOutcome outcome = executeSingleFlight(
                questionId + ":variant",
                uid,
                () -> readVariantCache(questionId),
                () -> tx.execute(status -> {
                    Map<String, Object> q = loadQuestionSnapshot(questionId, true, true);
                    if (q == null) {
                        throw new IllegalArgumentException("题目不存在或已下架");
                    }
                    fingerprintRef.set(questionFingerprint(q, true, true));
                    takeQuotaInTx(uid);
                    return "原题：\n" + q.get("stem")
                            + "\n选项：" + (q.get("option_json") == null ? "（无）" : q.get("option_json"))
                            + "\n答案：" + q.get("correct")
                            + "\n解析：" + (q.get("analysis") == null ? "（无）" : q.get("analysis"));
                }),
                SYS_VARIANT,
                (content, usedModel) -> {
                    String normalized = normalizeValidVariantJson(content);
                    if (normalized == null) {
                        log.warn("变式题模型返回非合法 JSON，跳过写入缓存 [questionId={}]", questionId);
                        return;
                    }
                    Map<String, Object> latest = loadQuestionSnapshot(questionId, true, true);
                    String expectedFp = fingerprintRef.get();
                    if (latest == null || expectedFp == null
                            || !expectedFp.equals(questionFingerprint(latest, true, true))) {
                        log.warn("题目在变式题生成期间已变更或下架，跳过写入缓存 [questionId={}]", questionId);
                        return;
                    }
                    jdbc.update("""
                            insert into ai_explain_cache (question_id, mode, answer_md, model) values (?, 'variant', ?, ?)
                            on conflict (question_id, mode) do update set answer_md = excluded.answer_md, model = excluded.model
                            """, questionId, normalized, usedModel);
                }
        );
        return Map.of("content", outcome.content(), "cached", outcome.cached());
    }

    private Map<String, Object> loadQuestionSnapshot(int questionId, boolean includeAnalysis, boolean includeCorrect) {
        String cols = "stem, option_json"
                + (includeAnalysis ? ", analysis" : "")
                + (includeCorrect ? ", correct" : "");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select %s
                  from t_question
                 where id = ? and not deleted and review_status = 'ok'
                """.formatted(cols), questionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static String questionFingerprint(Map<String, Object> q, boolean includeAnalysis, boolean includeCorrect) {
        StringBuilder sb = new StringBuilder()
                .append(q.get("stem")).append('\0')
                .append(q.get("option_json"));
        if (includeAnalysis) {
            sb.append('\0').append(q.get("analysis"));
        }
        if (includeCorrect) {
            sb.append('\0').append(q.get("correct"));
        }
        return sha256Prefix(sb.toString());
    }

    private String readVariantCache(int questionId) {
        List<Map<String, Object>> hit = jdbc.queryForList("""
                select c.answer_md
                  from ai_explain_cache c
                  join t_question q on q.id = c.question_id
                 where c.question_id = ? and c.mode = 'variant'
                   and not q.deleted and q.review_status = 'ok'
                """, questionId);
        if (hit.isEmpty()) {
            return null;
        }
        Object md = hit.getFirst().get("answer_md");
        return md == null ? "" : md.toString();
    }

    /**
     * 合并同题同模式并发生成请求：
     * - Leader 在短事务内扣减配额后调外部模型，若模型调用失败自动退回该次配额；
     * - Follower 复用在途结果避免缓存击穿；若 Leader 在扣配额阶段因个人额度耗尽退出，Follower 自动接棒。
     */
    private FlightOutcome executeSingleFlight(String flightKey,
                                              UUID uid,
                                              Supplier<String> cacheRecheck,
                                              Supplier<String> preCallInTx,
                                              String systemPrompt,
                                              BiConsumer<String, String> cacheWriter) {
        for (int attempt = 0; attempt < 4; attempt++) {
            AtomicBoolean isLeader = new AtomicBoolean(false);
            CompletableFuture<String> future = inflight.computeIfAbsent(flightKey, k -> {
                isLeader.set(true);
                return new CompletableFuture<>();
            });

            if (isLeader.get()) {
                try {
                    String lateHit = cacheRecheck.get();
                    if (lateHit != null) {
                        inflight.remove(flightKey, future);
                        future.complete(lateHit);
                        return new FlightOutcome(lateHit, true);
                    }
                    String userPrompt;
                    try {
                        userPrompt = preCallInTx.get();
                    } catch (RuntimeException preEx) {
                        // 先从 inflight 移除再唤醒 Follower，确保 Follower 重试时创建新 Flight 而非复读同一个失败 Future
                        inflight.remove(flightKey, future);
                        future.completeExceptionally(new LeaderPreCallException(preEx));
                        throw preEx;
                    }
                    String content;
                    try {
                        content = callModel(systemPrompt, userPrompt);
                    } catch (Throwable modelEx) {
                        refundQuotaSafely(uid);
                        inflight.remove(flightKey, future);
                        future.completeExceptionally(modelEx);
                        throw modelEx;
                    }
                    try {
                        cacheWriter.accept(content, model);
                    } catch (Exception cacheEx) {
                        log.warn("写入 AI 缓存表异常，不影响本次响应返回 [key={}]: {}", flightKey, cacheEx.getMessage());
                    }
                    inflight.remove(flightKey, future);
                    future.complete(content);
                    return new FlightOutcome(content, false);
                } catch (Throwable t) {
                    inflight.remove(flightKey, future);
                    if (!future.isDone()) {
                        future.completeExceptionally(t);
                    }
                    throw t;
                } finally {
                    inflight.remove(flightKey, future);
                }
            }

            try {
                String shared = future.get(65, TimeUnit.SECONDS);
                return new FlightOutcome(shared, true);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof LeaderPreCallException) {
                    continue;
                }
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new IllegalStateException("AI 服务暂时不可用，请稍后重试");
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("AI 请求已中断，请重试");
            } catch (TimeoutException te) {
                throw new IllegalStateException("AI 服务响应超时，请稍后重试");
            }
        }
        throw new IllegalStateException("AI 服务繁忙，请稍后重试");
    }

    private String queryUserRole(UUID uid) {
        if (uid == null) {
            throw new IllegalStateException("未登录");
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && uid.equals(auth.getPrincipal()) && auth.getAuthorities() != null && !auth.getAuthorities().isEmpty()) {
            for (GrantedAuthority ga : auth.getAuthorities()) {
                String name = ga.getAuthority();
                if ("ROLE_ADMIN".equals(name)) return "admin";
                if ("ROLE_UNLIMITED".equals(name)) return "unlimited";
            }
            return "user";
        }
        List<Map<String, Object>> rows = jdbc.queryForList("select role from profiles where id = ?", uid);
        Object role = rows.isEmpty() ? null : rows.getFirst().get("role");
        return role == null ? "user" : role.toString();
    }

    /** 校验用户已在正式会话作答过该题或该题已在用户错题本中（管理员豁免） */
    private void requireAnsweredOrWrong(UUID uid, int questionId, String role, String message) {
        if ("admin".equals(role)) {
            return;
        }
        Boolean answered = jdbc.queryForObject("""
                select exists (
                  select 1 from practice_answer where user_id = ? and question_id = ? and deleted_at is null
                  union all
                  select 1 from wrong_question where user_id = ? and question_id = ? and deleted_at is null
                )
                """, Boolean.class, uid, questionId, uid, questionId);
        if (!Boolean.TRUE.equals(answered)) {
            throw new IllegalStateException(message);
        }
    }

    /** 每日 AI 内容去重阅读防爬上限（200 题/天，不扣生成次数，防止批量抓取缓存表） */
    private void enforceDailyReadLimit(UUID uid, int questionId, String role) {
        if ("admin".equals(role) || "unlimited".equals(role)) {
            return;
        }
        String day = LocalDate.now(SHANGHAI).toString().replace("-", "");
        String key = "quiz:ai:read:" + uid + ":" + day;
        if (!tryAcquireReadSlot(key, day, questionId)) {
            throw new IllegalStateException("今日 AI 答疑查看题数已达 200 题上限，明天再来");
        }
    }

    private boolean tryAcquireReadSlot(String key, String day, int questionId) {
        if (redis != null) {
            try {
                Long ok = redis.execute(
                        ACQUIRE_READ_SCRIPT,
                        List.of(key),
                        String.valueOf(questionId),
                        String.valueOf(DAILY_READ_DISTINCT_LIMIT),
                        String.valueOf(READ_QUOTA_TTL.toSeconds())
                );
                if (ok != null) {
                    return Long.valueOf(1L).equals(ok);
                }
            } catch (Exception e) {
                log.warn("Redis AI 阅读限流异常，降级为本地内存限流: {}", e.getMessage());
            }
        }
        return localReadFallback.tryAcquire(key, day, questionId, DAILY_READ_DISTINCT_LIMIT);
    }

    private static final String SYS_WEEKLY = """
            你是江苏专转本（计算机专业大类）的学习顾问。
            根据学生最近 7 天的错题清单，用简明中文输出：
            1）薄弱知识点（按错误次数排序，最多 5 条）
            2）针对性建议（具体到该练什么）
            不要泛泛而谈，不要编造清单里没有的知识点。
            """;

    /** 错题周报：纳入每日 AI 配额，并按「用户 + 当日 + 错题摘要哈希」缓存 6 小时避免重复刷额度 */
    public Map<String, Object> weekly(UUID uid) {
        List<Map<String, Object>> wrongs = jdbc.queryForList("""
                select w.wrong_count as "wrongCount", left(q.stem, 60) as "stem",
                       coalesce(q.cat_l1, '') as "catL1", coalesce(q.cat_l3, '') as "catL3"
                  from wrong_question w join t_question q on q.id = w.question_id and not q.deleted
                 where w.user_id = ? and w.deleted_at is null and w.last_wrong_at > now() - interval '7 days'
                 order by w.wrong_count desc limit 40
                """, uid);
        if (wrongs.isEmpty()) {
            return Map.of("content", "最近 7 天没有错题，保持得不错。", "count", 0, "cached", false);
        }

        StringBuilder sb = new StringBuilder("错题清单（错误次数 | 考点 | 题干）：\n");
        for (Map<String, Object> w : wrongs) {
            sb.append(w.get("wrongCount")).append(" | ")
              .append(w.get("catL1")).append(" ").append(w.get("catL3")).append(" | ")
              .append(w.get("stem")).append("\n");
        }
        String prompt = sb.toString();
        String cacheKey = weeklyCacheKey(uid, prompt);

        String cached = readWeeklyCache(cacheKey);
        if (cached != null && !cached.isBlank()) {
            return Map.of("content", cached, "count", wrongs.size(), "cached", true);
        }

        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("AI 未配置密钥");
        }

        // 同一用户同批错题并发点击周报时合并单飞，防止重复扣费与重复调模型
        FlightOutcome outcome = executeSingleFlight(
                "weekly:" + cacheKey,
                uid,
                () -> null,
                () -> tx.execute(status -> {
                    takeQuotaInTx(uid);
                    return prompt;
                }),
                SYS_WEEKLY,
                (content, usedModel) -> writeWeeklyCache(cacheKey, content)
        );
        return Map.of("content", outcome.content(), "count", wrongs.size(), "cached", outcome.cached());
    }

    /** 校验并规范化变式题模型输出：剥离可选 Markdown 代码围栏，确认包含非空 stem 与 answer 的 JSON 对象 */
    private String normalizeValidVariantJson(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl < 0) {
                return null;
            }
            trimmed = trimmed.substring(firstNl + 1).trim();
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }
        try {
            JsonNode tree = om.readTree(trimmed);
            if (tree == null || !tree.isObject()) {
                return null;
            }
            JsonNode stem = tree.path("stem");
            JsonNode answer = tree.path("answer");
            if (!stem.isTextual() || stem.asText().isBlank()
                    || !answer.isTextual() || answer.asText().isBlank()) {
                return null;
            }
            return om.writeValueAsString(tree);
        } catch (Exception e) {
            return null;
        }
    }

    private String weeklyCacheKey(UUID uid, String prompt) {
        String day = LocalDate.now(SHANGHAI).toString().replace("-", "");
        return "quiz:ai:weekly:" + uid + ":" + day + ":" + sha256Prefix(prompt);
    }

    private String readWeeklyCache(String key) {
        if (redis == null) {
            return null;
        }
        try {
            return redis.opsForValue().get(key);
        } catch (Exception e) {
            log.warn("读取 AI 周报缓存失败，降级直连模型: {}", e.getMessage());
            return null;
        }
    }

    private void writeWeeklyCache(String key, String content) {
        if (redis == null || content == null || content.isBlank()) {
            return;
        }
        try {
            redis.opsForValue().set(key, content, WEEKLY_CACHE_TTL);
        } catch (Exception e) {
            log.warn("写入 AI 周报缓存失败: {}", e.getMessage());
        }
    }

    /** 在当前事务内先校验全站当日总预算熔断，再绑定用户并扣减个人当日 AI 配额 */
    private void takeQuotaInTx(UUID uid) {
        if (dailyGlobalLimit > 0) {
            Integer globalUsed = jdbc.queryForObject("""
                    select coalesce(sum(cnt), 0)
                      from ai_usage
                     where day = (now() at time zone 'Asia/Shanghai')::date
                    """, Integer.class);
            if (globalUsed != null && globalUsed >= dailyGlobalLimit) {
                throw new IllegalStateException("今日全站 AI 答疑额度已达上限，请明日再试");
            }
        }
        jdbc.queryForObject("select set_config('request.jwt.claim.sub', ?, true)", String.class, uid.toString());
        try {
            jdbc.queryForObject("select ai_quota_take(50)", Integer.class);
        } catch (org.springframework.dao.DataAccessException e) {
            String msg = String.valueOf(e.getMostSpecificCause().getMessage());
            if (msg.contains("上限")) {
                throw new IllegalStateException("今日 AI 次数已用完（50 次/天）");
            }
            throw e;
        }
    }

    /** 上游模型调用失败后补偿退回当日 1 次配额（静默容错，不掩盖原始上游错误） */
    private void refundQuotaSafely(UUID uid) {
        try {
            tx.execute(status -> {
                jdbc.queryForObject("select set_config('request.jwt.claim.sub', ?, true)", String.class, uid.toString());
                jdbc.queryForObject("select ai_quota_refund()", Integer.class);
                return null;
            });
        } catch (Exception e) {
            log.warn("补偿退还 AI 配额失败 (uid={}): {}", uid, e.getMessage());
        }
    }

    protected String callModel(String system, String user) {
        String body;
        try {
            body = om.writeValueAsString(Map.of(
                    "model", model,
                    "messages", List.of(Map.of("role", "system", "content", system),
                            Map.of("role", "user", "content", user)),
                    "stream", false));
        } catch (Exception e) {
            throw new IllegalStateException("请求构造失败");
        }
        try {
            String resp = client.post().uri("/chat/completions").body(body).retrieve().body(String.class);
            JsonNode node = om.readTree(resp);
            String content = node.path("choices").path(0).path("message").path("content").asText("");
            if (content.isBlank()) {
                log.warn("AI 模型返回空内容");
                throw new IllegalStateException("AI 服务暂时不可用，请稍后重试");
            }
            return content;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("AI 模型调用失败: {}", e.getMessage());
            throw new IllegalStateException("AI 服务暂时不可用，请稍后重试");
        }
    }

    private static String sha256Prefix(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
