package com.quiz.auth;

import com.quiz.config.ApiExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 邮箱验证控制器单元测试：验证 /verify 参数校验与 /resend 登录态拦截及委托调用。
 */
class EmailVerificationControllerTest {

    @Test
    void verifyValidatesBlankTokenAndDelegatesValidToken() throws Exception {
        EmailVerificationService service = mock(EmailVerificationService.class);
        when(service.verify("valid-token")).thenReturn("alice@example.com");

        EmailVerificationController controller = new EmailVerificationController(service);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(post("/api/auth/email/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("缺少验证令牌"));

        mvc.perform(post("/api/auth/email/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"valid-token\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.email").value("alice@example.com"));

        verify(service).verify("valid-token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resendRequiresLoginAndDelegatesForAuthenticatedUser() {
        EmailVerificationService service = mock(EmailVerificationService.class);
        UUID uid = UUID.randomUUID();
        when(service.sendForCurrent(uid)).thenReturn(true);

        EmailVerificationController controller = new EmailVerificationController(service);

        ResponseEntity<?> unauth = controller.resend(null);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(service, never()).sendForCurrent(any());

        ResponseEntity<?> ok = controller.resend(uid);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = (Map<String, Object>) ok.getBody();
        assertThat(body).containsEntry("ok", true).containsEntry("sent", true);
        verify(service).sendForCurrent(uid);
    }
}
