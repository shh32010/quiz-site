package com.quiz.ai;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * AI 控制器单元测试：验证空请求体/缺少 questionId 校验、委托调用及异常消息空值兜底。
 */
class AiControllerTest {

    @Test
    void validatesRequiredQuestionIdAndDelegatesEndpoints() {
        AiService ai = mock(AiService.class);
        UUID uid = UUID.randomUUID();
        when(ai.explain(uid, 1001, "guide")).thenReturn(Map.of("content", "解析"));
        when(ai.variant(uid, 1001)).thenReturn(Map.of("content", "{\"stem\":\"x\",\"answer\":\"A\"}"));
        when(ai.weekly(uid)).thenReturn(Map.of("content", "周报"));

        AiController controller = new AiController(ai);

        assertThatThrownBy(() -> controller.explain(uid, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("questionId");
        assertThatThrownBy(() -> controller.variant(uid, new AiController.Req(null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("questionId");

        assertThat(controller.explain(uid, new AiController.Req(1001, "guide"))).containsEntry("content", "解析");
        assertThat(controller.variant(uid, new AiController.Req(1001, null))).containsKey("content");
        assertThat(controller.weekly(uid)).containsEntry("content", "周报");
    }

    @Test
    void exceptionHandlerHandlesNullAndBlankMessagesWithoutNpe() {
        AiController controller = new AiController(mock(AiService.class));

        ResponseEntity<Map<String, String>> nullMsgResp = controller.handle(new IllegalStateException());
        assertThat(nullMsgResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(nullMsgResp.getBody()).containsEntry("message", "操作失败");

        ResponseEntity<Map<String, String>> customMsgResp = controller.handle(new IllegalStateException("超出今日上限"));
        assertThat(customMsgResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(customMsgResp.getBody()).containsEntry("message", "超出今日上限");
    }
}
