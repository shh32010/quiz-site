package com.quiz.ai;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * AI 答疑接口（需登录）。
 */
@RestController
@RequestMapping("/api/ai")
public class AiController {

    public record Req(Integer questionId, String mode) {}

    private final AiService ai;

    public AiController(AiService ai) {
        this.ai = ai;
    }

    @PostMapping("/explain")
    public Map<String, Object> explain(@AuthenticationPrincipal UUID uid, @RequestBody(required = false) Req req) {
        if (req == null || req.questionId() == null) {
            throw new IllegalArgumentException("questionId 必填");
        }
        return ai.explain(uid, req.questionId(), req.mode());
    }

    @PostMapping("/variant")
    public Map<String, Object> variant(@AuthenticationPrincipal UUID uid, @RequestBody(required = false) Req req) {
        if (req == null || req.questionId() == null) {
            throw new IllegalArgumentException("questionId 必填");
        }
        return ai.variant(uid, req.questionId());
    }

    @GetMapping("/weekly")
    public Map<String, Object> weekly(@AuthenticationPrincipal UUID uid) {
        return ai.weekly(uid);
    }

    @ExceptionHandler(IllegalStateException.class)
    public org.springframework.http.ResponseEntity<Map<String, String>> handle(IllegalStateException e) {
        String msg = e.getMessage() == null || e.getMessage().isBlank() ? "操作失败" : e.getMessage();
        return org.springframework.http.ResponseEntity.badRequest().body(Map.of("message", msg));
    }
}
