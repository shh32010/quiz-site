package com.quiz.question;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * 题目浏览器控制器单元测试：验证无筛选条件时对深分页上限的防御钳制，与有筛选条件时放行正常翻页。
 */
class QuestionControllerTest {

    @Test
    void pageCapsDepthWhenNoFilterIsProvidedToPreventFullDumpScraping() {
        QuestionService service = mock(QuestionService.class);
        when(service.page(any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Map.of("total", 0));

        QuestionController controller = new QuestionController(service);

        controller.page(null, "  ", null, null, null, null, 250, 50);
        verify(service).page(null, "  ", null, null, null, null, 10, 50);

        controller.page(40, null, null, null, null, null, 25, 50);
        verify(service).page(40, null, null, null, null, null, 25, 50);

        controller.page(null, "A", null, null, null, null, 25, 50);
        verify(service).page(null, "A", null, null, null, null, 25, 50);
    }
}
