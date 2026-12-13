package com.quiz.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quiz.announcement.AnnouncementController;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 管理后台题库检视、受控非金标题快修/回滚与安全缓存定向清理控制器（仅 admin）。
 * 严禁调用 Redis FLUSHDB，仅清空 6 个只读业务 Cache 命名空间，保留登录冷却与每日配额计数。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminQuestionController {

    private static final Logger log = LoggerFactory.getLogger(AdminQuestionController.class);

    public static final List<String> BUSINESS_CACHES = List.of(
            "chapterTree",
            "courseCounts",
            "knowledgeTree",
            "knowledgeSection",
            "paperList",
            "paperDetail"
    );

    private static final Map<String, String> CACHE_DESCRIPTIONS = Map.of(
            "chapterTree", "章节树与题量聚合（首页 / 按章节刷题）",
            "courseCounts", "八大课程/技能总题量统计",
            "knowledgeTree", "知识库三级考纲树",
            "knowledgeSection", "结构化讲义小节正文与随堂题",
            "paperList", "历年真题列表",
            "paperDetail", "历年真题分节详情"
    );

    public record QuestionUpdateReq(
            @NotBlank(message = "题干不能为空") @Size(max = 20000, message = "题干过长") String stem,
            @Size(max = 20000, message = "选项过长") String optionJson,
            @NotBlank(message = "标准答案不能为空") @Size(max = 4000, message = "标准答案过长") String correct,
            @Size(max = 20000, message = "解析过长") String analysis,
            @NotNull(message = "题型不能为空") @Min(value = 1, message = "题型不合法") @Max(value = 5, message = "题型不合法") Short questionType,
            @Min(value = 0, message = "填空数不合法") @Max(value = 20, message = "填空数不合法") Short blankCount,
            @NotNull(message = "分值不能为空") @Min(value = 1, message = "分值需在 1~50 之间") @Max(value = 50, message = "分值需在 1~50 之间") Short score,
            @NotBlank(message = "状态不能为空") String reviewStatus,
            @Size(max = 32, message = "质检标记过长") String qcGrade,
            Boolean forceResetAnswers,
            @Size(max = 300, message = "修改原因不能超过 300 字") String reason
    ) {}

    public record RollbackReq(@Size(max = 300, message = "回滚原因过长") String reason) {}

    public record CacheEvictReq(String namespace) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CacheManager cacheManager;
    private final AnnouncementController announcementController;
    private final AdminAuditService audit;

    public AdminQuestionController(JdbcTemplate jdbc,
                                   ObjectMapper mapper,
                                   CacheManager cacheManager,
                                   @Nullable AnnouncementController announcementController,
                                   AdminAuditService audit) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.cacheManager = cacheManager;
        this.announcementController = announcementController;
        this.audit = audit;
    }

    /** 题库检索（支持题号精确直达、题干/解析模糊搜索及多维状态筛选） */
    @GetMapping("/questions")
    public Map<String, Object> search(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "all") String reviewStatus,
                                      @RequestParam(defaultValue = "all") String qcGrade,
                                      @RequestParam(required = false) Integer type,
                                      @RequestParam(defaultValue = "false") boolean goldenOnly,
                                      @RequestParam(defaultValue = "1") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        int p = AdminQueryUtils.clampPage(page);
        int s = Math.min(Math.max(size, 1), 100);

        StringBuilder where = new StringBuilder(" where not q.deleted");
        List<Object> args = new ArrayList<>();

        String kw = q == null ? "" : q.trim();
        if (!kw.isEmpty()) {
            if (kw.matches("^#?\\d{1,9}$")) {
                int qid = Integer.parseInt(kw.startsWith("#") ? kw.substring(1) : kw);
                where.append(" and q.id = ?");
                args.add(qid);
            } else {
                String pattern = AdminQueryUtils.likeContains(kw);
                where.append(" and (q.stem ilike ? or coalesce(q.analysis, '') ilike ?)");
                args.add(pattern);
                args.add(pattern);
            }
        }

        String normReview = reviewStatus == null ? "all" : reviewStatus.trim().toLowerCase(Locale.ROOT);
        if ("ok".equals(normReview) || "quarantined".equals(normReview)) {
            where.append(" and q.review_status = ?");
            args.add(normReview);
        }

        String normQc = qcGrade == null ? "all" : qcGrade.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(normQc) && !normQc.isEmpty()) {
            where.append(" and coalesce(q.qc_grade, '') = ?");
            args.add(normQc);
        }

        if (type != null && type >= 1 && type <= 5) {
            where.append(" and q.question_type = ?");
            args.add(type);
        }

        if (goldenOnly) {
            where.append(" and q.is_golden");
        }

        Integer total = jdbc.queryForObject("select count(*) from t_question q" + where, Integer.class, args.toArray());

        List<Object> rowArgs = new ArrayList<>(args);
        rowArgs.add(s);
        rowArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select q.id, q.question_type as "questionType",
                       left(q.stem, 140) as "stemPreview",
                       q.correct, q.score, q.blank_count as "blankCount",
                       q.review_status as "reviewStatus",
                       q.qc_grade as "qcGrade",
                       q.is_golden as "isGolden",
                       q.has_image as "hasImage",
                       q.chapter_id as "chapterId",
                       trim(coalesce(c.code, '') || ' ' || coalesce(c.name, '')) as "chapterName",
                       (select count(*) from feedback f where f.question_id = q.id and f.status = 'open') as "openFeedbackCount"
                  from t_question q
                  left join t_chapter c on c.id = q.chapter_id
                """ + where + """
                 order by q.id desc
                 limit ? offset ?
                """, rowArgs.toArray());

        return Map.of("rows", rows, "total", total == null ? 0 : total, "page", p, "size", s);
    }

    /** 单题完整后台详情（供反馈内联预览与在线快修弹窗共用） */
    @GetMapping("/questions/{id}")
    public Map<String, Object> detail(@PathVariable int id) {
        List<Map<String, Object>> qs = jdbc.queryForList("""
                select q.id, q.question_type as "questionType",
                       q.subject_id as "subjectId",
                       q.stem, q.option_json as "optionJson",
                       q.correct, q.analysis,
                       q.score, q.blank_count as "blankCount",
                       q.review_status as "reviewStatus",
                       q.qc_grade as "qcGrade",
                       q.is_golden as "isGolden",
                       q.has_image as "hasImage",
                       q.source,
                       q.cat_l1 as "courseCode",
                       q.chapter_id as "chapterId",
                       c.level as "chapterLevel",
                       c.code as "chapterCode",
                       c.name as "chapterName",
                       case when c.level = 3 then c.parent_id when c.level = 2 then c.id end as "sectionId",
                       case when c.level = 3 then c.id end as "nodeId",
                       (with recursive anc as (
                          select x.id, x.parent_id, x.code, x.name, 0 as depth
                            from t_chapter x where x.id = q.chapter_id and not x.deleted
                          union all
                          select p.id, p.parent_id, p.code, p.name, a.depth + 1
                            from t_chapter p join anc a on p.id = a.parent_id where not p.deleted
                        )
                        select string_agg(trim(coalesce(code, '') || ' ' || name), ' › ' order by depth desc)
                          from anc) as "chapterPath",
                       case when q.has_image then (select string_agg(m[1], ',')
                          from t_text_content tc, regexp_matches(tc.content, '(/qimg/[A-Za-z0-9._-]+)', 'g') m
                         where tc.id = q.info_text_content_id) end as "imageUrls"
                  from t_question q
                  left join t_chapter c on c.id = q.chapter_id
                 where q.id = ? and not q.deleted
                """, id);
        if (qs.isEmpty()) {
            throw new IllegalArgumentException("题目不存在或已删除");
        }

        Map<String, Object> answerStats = jdbc.queryForMap("""
                select count(*) as "attempts",
                       count(*) filter (where not is_correct) as "wrongCount",
                       coalesce(round(100.0 * count(*) filter (where not is_correct) / nullif(count(*), 0), 1), 0) as "wrongPct"
                  from practice_answer
                 where question_id = ? and deleted_at is null
                """, id);

        List<Map<String, Object>> kps = jdbc.queryForList("""
                select kp.id, kp.title, kp.node_id as "nodeId"
                  from t_question_kp qk
                  join t_knowledge_point kp on kp.id = qk.kp_id
                 where qk.question_id = ? and not kp.deleted
                 order by kp.id
                """, id);

        List<Map<String, Object>> feedbacks = jdbc.queryForList("""
                select f.id, f.type, f.content, f.status, f.admin_note as "adminNote",
                       f.created_at as "createdAt", p.username
                  from feedback f
                  left join profiles p on p.id = f.user_id
                 where f.question_id = ?
                 order by f.created_at desc
                 limit 20
                """, id);

        List<Map<String, Object>> aiCaches = jdbc.queryForList("""
                select id, mode, model, created_at as "createdAt", left(answer_md, 160) as "preview"
                  from ai_explain_cache
                 where question_id = ?
                 order by created_at desc
                """, id);

        List<Map<String, Object>> audits = jdbc.queryForList("""
                select l.id, l.action, l.summary, l.created_at as "createdAt",
                       l.before_json::text as "beforeJson",
                       l.after_json::text as "afterJson",
                       p.username as "adminUsername"
                  from admin_audit_log l
                  left join profiles p on p.id = l.admin_id
                 where l.target_type = 'question' and l.target_id = ?
                 order by l.created_at desc
                 limit 10
                """, String.valueOf(id));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", qs.getFirst());
        out.put("answerStats", answerStats);
        out.put("kps", kps);
        out.put("feedbacks", feedbacks);
        out.put("aiCaches", aiCaches);
        out.put("audits", audits);
        return out;
    }

    /** 受控在线快修非金标题目（通过 SECURITY DEFINER 函数原子执行） */
    @PutMapping("/questions/{id}")
    public Map<String, Object> update(@AuthenticationPrincipal UUID adminId,
                                      @PathVariable int id,
                                      @Valid @RequestBody QuestionUpdateReq req) {
        String json = jdbc.queryForObject("""
                select admin_update_question(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)::text
                """,
                String.class,
                adminId,
                id,
                req.stem(),
                req.optionJson(),
                req.correct(),
                req.analysis(),
                req.questionType(),
                req.blankCount(),
                req.score(),
                req.reviewStatus(),
                req.qcGrade(),
                Boolean.TRUE.equals(req.forceResetAnswers()),
                req.reason() == null ? "" : req.reason());

        Map<String, Object> res = parseJsonMap(json);
        clearAllBusinessCaches();
        return res;
    }

    /** 一键将题目回滚至指定审计记录的修改前版本 */
    @PostMapping("/questions/rollback/{auditId}")
    public Map<String, Object> rollback(@AuthenticationPrincipal UUID adminId,
                                        @PathVariable long auditId,
                                        @Valid @RequestBody(required = false) RollbackReq req) {
        String reason = req == null || req.reason() == null ? "" : req.reason();
        String json = jdbc.queryForObject(
                "select admin_rollback_question(?, ?, ?)::text",
                String.class, adminId, auditId, reason);
        Map<String, Object> res = parseJsonMap(json);
        clearAllBusinessCaches();
        return res;
    }

    /** 单独清除某道题目的持久化 AI 解析缓存 */
    @Transactional
    @DeleteMapping("/questions/{id}/ai-cache")
    public Map<String, Object> clearQuestionAiCache(@AuthenticationPrincipal UUID adminId, @PathVariable int id) {
        int removed = jdbc.update("delete from ai_explain_cache where question_id = ?", id);
        audit.record(adminId, "cache.ai_question_evict", "question", String.valueOf(id),
                "清除题目 #" + id + " 的 AI 解析缓存（共 " + removed + " 条）",
                null, Map.of("removed", removed));
        return Map.of("ok", true, "removed", removed);
    }

    /** 查看业务缓存命名空间与 AI 缓存统计 */
    @GetMapping("/cache/status")
    public Map<String, Object> cacheStatus() {
        List<Map<String, Object>> namespaces = BUSINESS_CACHES.stream()
                .map(name -> Map.<String, Object>of(
                        "name", name,
                        "description", CACHE_DESCRIPTIONS.getOrDefault(name, name)))
                .toList();
        List<Map<String, Object>> aiByMode = jdbc.queryForList("""
                select mode, count(*) as "count"
                  from ai_explain_cache
                 group by mode
                 order by "count" desc
                """);
        return Map.of("namespaces", namespaces, "aiByMode", aiByMode);
    }

    /** 按白名单定向刷新只读业务缓存（禁止清空登录防爆破与每日限流计数） */
    @PostMapping("/cache/evict")
    public Map<String, Object> evictCache(@AuthenticationPrincipal UUID adminId,
                                          @RequestBody(required = false) CacheEvictReq req) {
        String ns = req == null || req.namespace() == null || req.namespace().isBlank()
                ? "all"
                : req.namespace().trim();

        List<String> cleared = new ArrayList<>();
        if ("all".equalsIgnoreCase(ns)) {
            List<String> failed = new ArrayList<>();
            for (String name : BUSINESS_CACHES) {
                try {
                    Cache c = cacheManager.getCache(name);
                    if (c != null) {
                        c.clear();
                    }
                    cleared.add(name);
                } catch (Exception e) {
                    log.warn("手动刷新缓存命名空间 {} 失败: {}", name, e.getMessage());
                    failed.add(name);
                }
            }
            if (announcementController != null) {
                try {
                    announcementController.clearMemoryCache();
                    cleared.add("announcementMemory");
                } catch (Exception e) {
                    log.warn("手动刷新公告内存缓存失败: {}", e.getMessage());
                    failed.add("announcementMemory");
                }
            }
            if (!failed.isEmpty()) {
                throw new IllegalStateException("部分缓存刷新失败：" + String.join(", ", failed));
            }
        } else if (BUSINESS_CACHES.contains(ns)) {
            Cache c = cacheManager.getCache(ns);
            if (c != null) {
                c.clear();
            }
            cleared.add(ns);
        } else {
            throw new IllegalArgumentException("不支持的缓存命名空间：" + ns);
        }

        audit.record(adminId, "cache.evict", "cache", ns,
                "定向刷新业务缓存：" + String.join(", ", cleared),
                null, Map.of("cleared", cleared));
        return Map.of("ok", true, "cleared", cleared);
    }

    private void clearAllBusinessCaches() {
        for (String name : BUSINESS_CACHES) {
            try {
                Cache cache = cacheManager.getCache(name);
                if (cache != null) {
                    cache.clear();
                }
            } catch (Exception e) {
                log.warn("定向刷新缓存命名空间 {} 失败，已忽略（将在 TTL 后自然过期）: {}", name, e.getMessage());
            }
        }
        if (announcementController != null) {
            try {
                announcementController.clearMemoryCache();
            } catch (Exception e) {
                log.warn("刷新公告内存缓存失败，已忽略: {}", e.getMessage());
            }
        }
    }

    private Map<String, Object> parseJsonMap(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("解析数据库返回结果失败");
        }
    }
}
