package com.quiz.stats;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * 第一方访问统计采集：只存页面路径、匿名访客 ID、来源域名、是否移动端。
 * 不记录 IP 和原始 User-Agent；同一访客同一路径 30 秒内只记一次。
 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final JdbcTemplate jdbc;

    public StatsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CollectReq(String path, String visitorId, String referrer, Boolean mobile) {}

    @Transactional
    @PostMapping("/collect")
    public Map<String, Object> collect(@RequestBody(required = false) CollectReq req,
                                       HttpServletRequest request) {
        if (req == null) {
            return Map.of("ok", true);
        }
        String path = normalizePath(req.path());
        String visitor = normalizeVisitor(req.visitorId());
        if (path == null || visitor == null) {
            return Map.of("ok", true);
        }

        String ua = request.getHeader("User-Agent");
        if (ua == null || ua.isBlank() || isBot(ua)) {
            return Map.of("ok", true);
        }

        // 同一访客+路径的事务级 advisory lock，避免并发“先查后插”同时插入
        jdbc.queryForList("select pg_advisory_xact_lock(hashtext(?), hashtext(?))", visitor, path);

        Integer recent = jdbc.queryForObject("""
                select count(*) from page_view
                 where visitor_id = ? and path = ? and created_at > now() - interval '30 seconds'
                """, Integer.class, visitor, path);
        if (recent != null && recent > 0) {
            return Map.of("ok", true);
        }

        jdbc.update("""
                insert into page_view(path, visitor_id, referrer_host, is_mobile)
                values (?, ?, ?, ?)
                """, path, visitor, normalizeReferrer(req.referrer()), Boolean.TRUE.equals(req.mobile()));

        return Map.of("ok", true);
    }

    private static String normalizePath(String raw) {
        if (raw == null) {
            return null;
        }
        String path = raw.trim();
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        // 折叠连续斜杠并按小写拦截敏感前缀，防 //admin / /ADMIN 或带重置令牌路径被采样入库
        path = path.replaceAll("/{2,}", "/");
        if (!path.startsWith("/") || path.length() > 200) {
            return null;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/api/") || lower.startsWith("/_nuxt") || lower.startsWith("/qimg/")
                || lower.equals("/admin") || lower.startsWith("/admin/")
                || lower.startsWith("/verify-email")
                || lower.equals("/reset") || lower.startsWith("/reset/")
                || lower.equals("/forgot") || lower.startsWith("/forgot/")) {
            return null;
        }
        return path.matches("^/[A-Za-z0-9/_-]*$") ? path : null;
    }

    private static String normalizeVisitor(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return value.matches("^[A-Za-z0-9_-]{8,64}$") ? value : null;
    }

    private static String normalizeReferrer(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            String host = URI.create(raw.trim()).getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            return host.length() > 128 ? host.substring(0, 128) : host;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isBot(String userAgent) {
        String ua = userAgent.toLowerCase(Locale.ROOT);
        return ua.contains("bot") || ua.contains("spider") || ua.contains("crawler")
                || ua.contains("headless") || ua.contains("curl") || ua.contains("wget")
                || ua.contains("python-requests") || ua.contains("uptimerobot");
    }
}
