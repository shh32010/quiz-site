package com.quiz.practice;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 轻量级用户标记汇总接口：一次请求返回当前用户的全量错题 ID/错次与收藏 ID 列表（不含题干大文本，无 300 题截断）。
 * 专供前端章节题目列表角标与页内筛选索引使用。
 */
@RestController
@RequestMapping("/api/practice")
public class UserMarksController {

    private final JdbcTemplate jdbc;

    public UserMarksController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/marks")
    public Map<String, Object> marks(@AuthenticationPrincipal UUID uid) {
        List<Map<String, Object>> wrong = jdbc.queryForList("""
                select w.question_id as "questionId",
                       w.wrong_count as "wrongCount",
                       w.resolved
                  from wrong_question w
                  join t_question q on q.id = w.question_id
                 where w.user_id = ? and w.deleted_at is null and not q.deleted
                """, uid);

        List<Integer> favorites = jdbc.queryForList("""
                select f.question_id
                  from favorite_question f
                  join t_question q on q.id = f.question_id
                 where f.user_id = ? and not q.deleted
                """, Integer.class, uid);

        return Map.of("wrong", wrong, "favorites", favorites);
    }
}
