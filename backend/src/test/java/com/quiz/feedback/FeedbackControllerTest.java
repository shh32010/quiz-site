package com.quiz.feedback;

import com.quiz.config.ApiExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户反馈控制器单元测试（验证反馈闭环 /api/feedback/mine 与提交通道校验）。
 */
class FeedbackControllerTest {

    @Test
    void mineReturnsCurrentUserFeedbackWithStatusAndAdminNote() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID uid = UUID.randomUUID();
        List<Map<String, Object>> fakeRows = List.of(
                Map.of(
                        "id", 101L,
                        "questionId", 364975,
                        "type", "answer",
                        "content", "答案应为 B",
                        "status", "handled",
                        "adminNote", "已修正选项与答案，并清空错题记录",
                        "createdAt", "2026-10-30T10:00:00Z"
                )
        );
        when(jdbc.queryForList(anyString(), eq(uid))).thenReturn(fakeRows);

        FeedbackController controller = new FeedbackController(jdbc);
        Map<String, Object> res = controller.mine(uid);

        assertThat(res.get("rows")).isEqualTo(fakeRows);
        verify(jdbc).queryForList(anyString(), eq(uid));
    }

    @Test
    void submitRejectsBlankOrOversizedContentAndSucceedsForValidPayload() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        FeedbackController controller = new FeedbackController(jdbc);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(post("/api/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"questionId\":1001,\"type\":\"other\",\"content\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请填写反馈内容"));

        mvc.perform(post("/api/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"questionId\":1001,\"type\":\"other\",\"content\":\"" + "a".repeat(2001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("反馈内容不能超过 2000 字"));

        verifyNoInteractions(jdbc);

        UUID uid = UUID.randomUUID();
        when(jdbc.queryForObject(startsWith("select set_config"), eq(String.class), eq(uid.toString()))).thenReturn("");
        when(jdbc.queryForObject(startsWith("select submit_feedback"), eq(String.class),
                eq(1001), eq("answer"), eq("标准答案应为 B"), isNull()))
                .thenReturn("{\"ok\":true,\"id\":55}");
        when(jdbc.queryForObject(contains("with target as"), eq(Integer.class), eq(1001), eq(1001)))
                .thenReturn(8);

        Map<String, Object> res = controller.submit(uid, new FeedbackController.Req(1001, "answer", "标准答案应为 B"));
        assertThat(res.get("ok")).isEqualTo(true);
        assertThat(res.get("id")).isEqualTo(55);
        assertThat(res.get("similarCount")).isEqualTo(8);
    }
}
