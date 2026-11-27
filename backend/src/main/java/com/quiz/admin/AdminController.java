package com.quiz.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 管理后台概览大盘与访问/学习活跃多维趋势控制器（仅 admin）。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final JdbcTemplate jdbc;

    public AdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 概览核心指标大盘（兼容历史键名并扩展用户、题库、待办与 AI 缓存统计） */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return jdbc.queryForMap("""
                select (select count(*) from profiles)                                                           as "users",
                       (select count(*) from profiles where role = 'unlimited')                                  as "usersUnlimited",
                       (select count(*) from profiles where coalesce(disabled, false))                           as "usersDisabled",
                       (select count(*) from profiles
                         where last_login_at >= ((now() at time zone 'Asia/Shanghai')::date)::timestamp at time zone 'Asia/Shanghai') as "usersActiveToday",
                       (select count(*) from t_question where not deleted and review_status = 'ok')              as "activeQuestions",
                       (select count(*) from t_question where not deleted and review_status = 'quarantined')     as "quarantinedQuestions",
                       (select count(*) from practice_session where deleted_at is null)                          as "sessions",
                       (select count(*) from practice_answer where deleted_at is null)                           as "answers",
                       (select count(*) from practice_answer
                         where deleted_at is null
                           and answered_at >= ((now() at time zone 'Asia/Shanghai')::date)::timestamp at time zone 'Asia/Shanghai') as "answersToday",
                       (select count(*) from wrong_question where not resolved and deleted_at is null)           as "wrongPending",
                       (select count(*) from feedback where status = 'open')                                     as "feedbackPending",
                       (select count(*) from password_reset_request where status = 'open')                       as "resetPending",
                       coalesce((select sum(cnt) from ai_usage where day = (now() at time zone 'Asia/Shanghai')::date), 0) as "aiCallsToday",
                       (select count(*) from ai_explain_cache)                                                   as "aiCacheEntries"
                """);
    }

    /** 访问与学习趋势：近 N 天 PV/UV、热门页面、来源域名 Top 15 及每日注册/答题/AI 调用趋势 */
    @GetMapping("/visits")
    public Map<String, Object> visits(@RequestParam(defaultValue = "7") int days) {
        int d = Math.min(Math.max(days, 1), 90);
        String start = "((now() at time zone 'Asia/Shanghai')::date - (?::int - 1))::timestamp at time zone 'Asia/Shanghai'";
        Map<String, Object> summary = jdbc.queryForMap("""
                select count(*) as "pv",
                       count(distinct visitor_id) as "uv",
                       count(*) filter (where is_mobile) as "mobilePv"
                  from page_view
                 where created_at >= %s
                """.formatted(start), d);
        List<Map<String, Object>> daily = jdbc.queryForList("""
                with days as (
                  select generate_series(
                    (now() at time zone 'Asia/Shanghai')::date - (?::int - 1),
                    (now() at time zone 'Asia/Shanghai')::date,
                    interval '1 day'
                  )::date as day
                ),
                agg as (
                  select (created_at at time zone 'Asia/Shanghai')::date as day,
                         count(*) as pv,
                         count(distinct visitor_id) as uv
                    from page_view
                   where created_at >= %s
                   group by 1
                )
                select to_char(d.day, 'MM-DD') as "day",
                       to_char(d.day, 'YYYY-MM-DD') as "date",
                       coalesce(agg.pv, 0) as "pv",
                       coalesce(agg.uv, 0) as "uv"
                  from days d
                  left join agg on agg.day = d.day
                 order by d.day
                """.formatted(start), d, d);
        List<Map<String, Object>> learningDaily = jdbc.queryForList("""
                with days as (
                  select generate_series(
                    (now() at time zone 'Asia/Shanghai')::date - (?::int - 1),
                    (now() at time zone 'Asia/Shanghai')::date,
                    interval '1 day'
                  )::date as day
                ),
                reg as (
                  select (created_at at time zone 'Asia/Shanghai')::date as day, count(*) as cnt
                    from profiles where created_at >= %s group by 1
                ),
                ans as (
                  select (answered_at at time zone 'Asia/Shanghai')::date as day, count(*) as cnt
                    from practice_answer where deleted_at is null and answered_at >= %s group by 1
                ),
                ai as (
                  select day, coalesce(sum(cnt), 0) as cnt
                    from ai_usage where day >= (now() at time zone 'Asia/Shanghai')::date - (?::int - 1) group by 1
                )
                select to_char(d.day, 'MM-DD') as "day",
                       to_char(d.day, 'YYYY-MM-DD') as "date",
                       coalesce(reg.cnt, 0) as "registrations",
                       coalesce(ans.cnt, 0) as "answers",
                       coalesce(ai.cnt, 0) as "aiCalls"
                  from days d
                  left join reg on reg.day = d.day
                  left join ans on ans.day = d.day
                  left join ai on ai.day = d.day
                 order by d.day
                """.formatted(start, start), d, d, d, d);
        List<Map<String, Object>> top = jdbc.queryForList("""
                select path,
                       count(*) as "pv",
                       count(distinct visitor_id) as "uv"
                  from page_view
                 where created_at >= %s
                 group by path
                 order by "pv" desc
                 limit 20
                """.formatted(start), d);
        List<Map<String, Object>> referrers = jdbc.queryForList("""
                select coalesce(nullif(referrer_host, ''), '直接访问') as "referrer",
                       count(*) as "pv",
                       count(distinct visitor_id) as "uv"
                  from page_view
                 where created_at >= %s
                 group by 1
                 order by "pv" desc
                 limit 15
                """.formatted(start), d);
        return Map.of(
                "days", d,
                "summary", summary,
                "daily", daily,
                "learningDaily", learningDaily,
                "top", top,
                "referrers", referrers
        );
    }
}
