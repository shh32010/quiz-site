package com.quiz.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 解析 Authorization: Bearer <jwt>，把用户 id 放进 SecurityContext。
 * 同时校验 token 版本：改密/重置密码后，旧 token 立即失效。
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);

    private final JwtService jwtService;
    private final JdbcTemplate jdbc;

    public JwtAuthFilter(JwtService jwtService, JdbcTemplate jdbc) {
        this.jwtService = jwtService;
        this.jdbc = jdbc;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            JwtService.TokenInfo info = jwtService.parse(token);
            String role = info == null ? null : currentRole(info);
            if (role != null) {
                List<SimpleGrantedAuthority> authorities = switch (role) {
                    case "admin" -> List.of(new SimpleGrantedAuthority("ROLE_ADMIN"));
                    case "unlimited" -> List.of(
                            new SimpleGrantedAuthority("ROLE_USER"),
                            new SimpleGrantedAuthority("ROLE_UNLIMITED"));
                    default -> List.of(new SimpleGrantedAuthority("ROLE_USER"));
                };
                var auth = new UsernamePasswordAuthenticationToken(info.uid(), null, authorities);
                SecurityContextHolder.getContext().setAuthentication(auth);
            }
        }
        chain.doFilter(req, res);
    }

    /**
     * 用数据库中的 role + token_version + disabled 校验；
     * 角色变更或账号停用立即生效，用户不存在、已停用或版本不一致均视为未登录。
     */
    private String currentRole(JwtService.TokenInfo info) {
        List<java.util.Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(
                    "select role, coalesce(token_version, 0) as ver, coalesce(disabled, false) as disabled from profiles where id = ?",
                    info.uid());
        } catch (DataAccessException e) {
            // 数据库瞬时故障时降级为未认证放行，避免公开已缓存接口被连带返回 500
            log.warn("JWT 校验查库异常，降级为未认证放行: {}", e.getMessage());
            return null;
        }
        if (rows.isEmpty()) {
            return null;
        }
        if (Boolean.TRUE.equals(rows.get(0).get("disabled"))) {
            return null;
        }
        Object ver = rows.get(0).get("ver");
        if (!(ver instanceof Number) || ((Number) ver).intValue() != info.version()) {
            return null;
        }
        Object role = rows.get(0).get("role");
        return role == null ? "user" : role.toString();
    }
}
