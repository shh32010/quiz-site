package com.quiz.config;

import com.quiz.auth.AuthController;
import com.quiz.auth.EmailVerificationService;
import com.quiz.auth.JwtAuthFilter;
import com.quiz.auth.JwtService;
import com.quiz.auth.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 核心路由安全矩阵、CORS 白名单与参数校验契约测试：
 * 真实挂载 SecurityFilterChain + JwtAuthFilter + ApiExceptionHandler，
 * 防御路径规则顺序误改、角色越权、跨域凭证泄露与 @Valid 校验失效。
 */
@WebMvcTest(controllers = {AuthController.class, SecurityContractTest.ContractProbeController.class})
@Import({
        SecurityConfig.class,
        JwtAuthFilter.class,
        ApiExceptionHandler.class,
        SecurityContractTest.TestJwtConfig.class,
        SecurityContractTest.ContractProbeController.class
})
class SecurityContractTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private EmailVerificationService emailVerificationService;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    @TestConfiguration
    static class TestJwtConfig {
        @Bean
        JwtService jwtService() {
            return new JwtService("0123456789abcdef0123456789abcdef", 3600);
        }
    }

    /** 路由探针控制器：映射各安全分区与子路径优先级的代表性端点 */
    @RestController
    static class ContractProbeController {
        @GetMapping("/api/health")
        Map<String, Object> health() {
            return Map.of("status", "UP");
        }

        @GetMapping("/actuator/health")
        Map<String, Object> actuatorHealth() {
            return Map.of("status", "UP");
        }

        @GetMapping("/actuator/info")
        Map<String, Object> actuatorInfo() {
            return Map.of("app", "quiz-backend");
        }

        @GetMapping("/api/chapters/tree")
        List<Object> chaptersTree() {
            return List.of();
        }

        @GetMapping("/api/announcement")
        Map<String, Object> announcementPublic() {
            return Map.of("title", "公告");
        }

        @PutMapping("/api/admin/announcement")
        Map<String, Object> announcementAdmin() {
            return Map.of("ok", true);
        }

        @GetMapping("/api/knowledge/tree")
        List<Object> knowledgeTree() {
            return List.of();
        }

        @GetMapping("/api/knowledge/progress")
        Map<String, Object> knowledgeProgress() {
            return Map.of("rows", List.of());
        }

        @PutMapping("/api/knowledge/progress/{id}")
        Map<String, Object> saveKnowledgeProgress(@PathVariable int id) {
            return Map.of("id", id, "ok", true);
        }

        @PostMapping("/api/auth/email/verify")
        Map<String, Object> verifyEmailProbe() {
            return Map.of("verified", true);
        }

        @PostMapping("/api/auth/email/resend")
        Map<String, Object> resendEmailProbe() {
            return Map.of("sent", true);
        }

        @GetMapping("/api/practice/history")
        Map<String, Object> practiceHistory() {
            return Map.of("rows", List.of());
        }

        @GetMapping("/api/admin/stats")
        Map<String, Object> adminStats() {
            return Map.of("ok", true);
        }

        @PutMapping("/api/admin/questions/{id}")
        Map<String, Object> adminUpdateQuestion(@PathVariable int id) {
            return Map.of("ok", true, "questionId", id);
        }

        @GetMapping("/api/admin/users")
        Map<String, Object> adminUsers() {
            return Map.of("rows", List.of());
        }

        @GetMapping("/api/admin/audit-logs")
        Map<String, Object> adminAuditLogs() {
            return Map.of("rows", List.of());
        }

        @GetMapping("/api/unmapped-internal")
        Map<String, Object> unmappedInternal() {
            return Map.of("secret", true);
        }
    }

    private String issueLiveToken(String role, int dbTokenVersion, int jwtVersion) {
        return issueTokenWithStatus(role, dbTokenVersion, jwtVersion, false);
    }

    private String issueTokenWithStatus(String role, int dbTokenVersion, int jwtVersion, boolean disabled) {
        UUID uid = UUID.randomUUID();
        when(jdbcTemplate.queryForList(contains("from profiles where id = ?"), eq(uid)))
                .thenReturn(List.of(Map.of("role", role, "ver", dbTokenVersion, "disabled", disabled)));
        return jwtService.issue(uid, "u_" + role, role, jwtVersion);
    }

    @Test
    void publicReadEndpointsAllowAnonymousAndStaleTokenWithoutTriggering401Loop() throws Exception {
        String staleToken = issueLiveToken("user", 5, 1);

        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/api/announcement")).andExpect(status().isOk());
        mvc.perform(get("/api/knowledge/tree")).andExpect(status().isOk());

        // 公开邮件验证链接不要求登录态
        mvc.perform(post("/api/auth/email/verify")).andExpect(status().isOk());

        // 携带失效旧 Token 浏览公开只读接口仍应正常返回 200，避免前端公开页陷入 401 循环
        mvc.perform(get("/api/chapters/tree").header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isOk());
    }

    @Test
    void protectedRoutesRejectAnonymousWith401JsonAndRespectWildcardPrecedence() throws Exception {
        // /api/practice/** 需登录
        mvc.perform(get("/api/practice/history"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未登录或登录已过期"));

        // /api/knowledge/progress/** 根路径与带参子路径均必须在公开 /api/knowledge/** 之前拦截
        mvc.perform(get("/api/knowledge/progress"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未登录或登录已过期"));
        mvc.perform(put("/api/knowledge/progress/238")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"learned\":true}"))
                .andExpect(status().isUnauthorized());

        // /api/auth/email（绑邮）、/api/auth/email/resend、/api/auth/me、/api/auth/password 均强制需登录
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"secret123\",\"email\":\"a@example.com\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/email/resend")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"123456\",\"newPassword\":\"654321\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void staleTokenVersionIsRejectedAs401OnAuthenticatedRoute() throws Exception {
        String staleToken = issueLiveToken("user", 3, 2);

        mvc.perform(get("/api/practice/history")
                        .header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void roleMatrixEnforcesAdminOnlyOnAdminAndActuatorInfoRoutes() throws Exception {
        String userToken = issueLiveToken("user", 0, 0);
        String unlimitedToken = issueLiveToken("unlimited", 0, 0);
        String adminToken = issueLiveToken("admin", 0, 0);

        // 普通用户可访问练习与阅读进度子路径，但访问 /api/admin/** 与 /actuator/info 必须返回 403
        mvc.perform(get("/api/practice/history").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk());
        mvc.perform(put("/api/knowledge/progress/238")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"learned\":true}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/stats").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权访问"));
        mvc.perform(put("/api/admin/announcement").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/actuator/info").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // 免限用户（unlimited）同样无后台与 Actuator 权限
        mvc.perform(get("/api/practice/history").header("Authorization", "Bearer " + unlimitedToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/stats").header("Authorization", "Bearer " + unlimitedToken))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/questions/1").header("Authorization", "Bearer " + unlimitedToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // 管理员允许访问 /api/admin/** 新旧全部模块与 /actuator/info
        mvc.perform(get("/api/admin/stats").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(put("/api/admin/announcement").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mvc.perform(put("/api/admin/questions/1").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mvc.perform(get("/actuator/info").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.app").value("quiz-backend"));

        // 未声明进白名单的任意端点触发 anyRequest().denyAll()，即便管理员也必须返回 403
        mvc.perform(get("/api/unmapped-internal").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void disabledUserAndAdminTokensAreImmediatelyRejectedAs401() throws Exception {
        String disabledUserToken = issueTokenWithStatus("user", 0, 0, true);
        String disabledAdminToken = issueTokenWithStatus("admin", 0, 0, true);

        mvc.perform(get("/api/practice/history").header("Authorization", "Bearer " + disabledUserToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未登录或登录已过期"));

        mvc.perform(get("/api/admin/stats").header("Authorization", "Bearer " + disabledAdminToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未登录或登录已过期"));
    }

    @Test
    void corsPreflightAllowsTrustedOriginAndRejectsUntrustedOrigin() throws Exception {
        mvc.perform(options("/api/practice/history")
                        .header("Origin", "https://quiz.teacher-wishes.asia")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://quiz.teacher-wishes.asia"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));

        mvc.perform(options("/api/practice/history")
                        .header("Origin", "https://evil.example.com")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());

        mvc.perform(options("/api/practice/history")
                        .header("Origin", "http://101.37.14.222")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());

        mvc.perform(options("/api/practice/history")
                        .header("Origin", "https://101-37-14-222.sslip.io")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());

        mvc.perform(options("/api/practice/history")
                        .header("Origin", "https://sub.teacher-wishes.asia")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());
    }

    @Test
    void validationAndMalformedJsonReturnSanitized400ViaApiExceptionHandler() throws Exception {
        // 用户名长度不足 3 位触发 @Valid MethodArgumentNotValidException -> 400
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"ab\",\"password\":\"secret123\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("用户名需 3-32 位字母数字下划线"));

        // 畸形 JSON 触发 HttpMessageNotReadableException -> 400 脱敏提示
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求体格式不正确"));
    }
}
