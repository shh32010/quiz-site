package com.quiz.compose;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * 随机组卷控制器单元测试：验证 /start 缺省请求体或 subject 为空时安全回退默认学科 4。
 */
class ComposeControllerTest {

    @Test
    void startHandlesNullBodyAndDefaultsSubjectTo4() {
        ComposeService service = mock(ComposeService.class);
        UUID uid = UUID.randomUUID();
        when(service.start(uid, 4)).thenReturn(Map.of("sessionId", 10L));
        when(service.start(uid, 5)).thenReturn(Map.of("sessionId", 11L));

        ComposeController controller = new ComposeController(service);

        assertThat(controller.start(uid, null).get("sessionId")).isEqualTo(10L);
        assertThat(controller.start(uid, new ComposeController.StartReq(null)).get("sessionId")).isEqualTo(10L);
        assertThat(controller.start(uid, new ComposeController.StartReq(5)).get("sessionId")).isEqualTo(11L);
        verify(service, times(2)).start(uid, 4);
        verify(service, times(1)).start(uid, 5);
    }
}
