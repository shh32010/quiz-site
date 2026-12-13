package com.quiz.favorite;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 收藏夹（支持服务端分页，返回真实总收藏数）。
 */
@RestController
@RequestMapping("/api/favorites")
public class FavoriteController {

    private final JdbcTemplate jdbc;

    public FavoriteController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    public Map<String, Object> list(@AuthenticationPrincipal UUID uid,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        int safePage = Math.min(Math.max(page, 1), 10_000);
        int safeSize = Math.min(Math.max(size, 1), 200);
        int offset = (safePage - 1) * safeSize;

        Integer total = jdbc.queryForObject("""
                select count(*) from favorite_question f
                  join t_question q on q.id = f.question_id
                 where f.user_id = ? and not q.deleted
                """, Integer.class, uid);

        List<Map<String, Object>> rows = jdbc.queryForList("""
                select f.question_id as "questionId", f.created_at as "createdAt",
                       q.question_type as "questionType", q.stem,
                       q.review_status as "reviewStatus",
                       (q.review_status = 'ok') as "available",
                       coalesce(c.code || ' ', '') || c.name as "kps"
                  from favorite_question f
                  join t_question q on q.id = f.question_id
                  left join t_chapter c on c.id = q.chapter_id and not c.deleted
                 where f.user_id = ? and not q.deleted
                 order by f.created_at desc, f.question_id desc
                 limit ? offset ?
                """, uid, safeSize, offset);

        return Map.of(
                "total", total == null ? 0 : total,
                "page", safePage,
                "size", safeSize,
                "rows", rows
        );
    }

    @PostMapping("/{questionId}")
    public Map<String, Object> add(@AuthenticationPrincipal UUID uid, @PathVariable int questionId) {
        int affected = jdbc.update("""
                insert into favorite_question (user_id, question_id)
                select ?, id from t_question where id = ? and not deleted
                on conflict do nothing
                """, uid, questionId);
        if (affected == 0) {
            Integer existing = jdbc.queryForObject("""
                    select count(*)
                      from favorite_question f
                      join t_question q on q.id = f.question_id
                     where f.user_id = ? and f.question_id = ? and not q.deleted
                    """, Integer.class, uid, questionId);
            if (existing == null || existing == 0) {
                throw new IllegalArgumentException("题目不存在或已删除");
            }
        }
        return Map.of("favorited", true);
    }

    @DeleteMapping("/{questionId}")
    public Map<String, Object> remove(@AuthenticationPrincipal UUID uid, @PathVariable int questionId) {
        jdbc.update("delete from favorite_question where user_id = ? and question_id = ?", uid, questionId);
        return Map.of("favorited", false);
    }

    @GetMapping("/{questionId}")
    public Map<String, Object> check(@AuthenticationPrincipal UUID uid, @PathVariable int questionId) {
        Integer n = jdbc.queryForObject("""
                select count(*)
                  from favorite_question f
                  join t_question q on q.id = f.question_id
                 where f.user_id = ? and f.question_id = ? and not q.deleted
                """, Integer.class, uid, questionId);
        return Map.of("favorited", n != null && n > 0);
    }
}
