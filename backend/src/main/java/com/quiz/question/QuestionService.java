package com.quiz.question;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 题目浏览（只读）：章节子树 / 课程 / 全库分页。
 * 注意：返回字段**不含 correct**，答案只在作答后经受控接口下发。
 */
@Service
public class QuestionService {

    private final JdbcTemplate jdbc;

    public QuestionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLS = """
            id, question_type as "questionType", stem, option_json as "optionJson", score,
            blank_count as "blankCount", has_image as "hasImage",
            chapter_id as "chapterId", cat_l1 as "catL1",
            (select c.code from t_chapter c where c.id = v_question_public.chapter_id) as "chapterCode",
            (select c.name from t_chapter c where c.id = v_question_public.chapter_id) as "chapterName",
            (with recursive anc as (
               select c.id, c.parent_id, c.code, c.name, 0 as depth
                 from t_chapter c where c.id = v_question_public.chapter_id
               union all
               select p.id, p.parent_id, p.code, p.name, a.depth + 1
                 from t_chapter p join anc a on p.id = a.parent_id
             )
             select string_agg(trim(coalesce(code, '') || ' ' || name), ' › ' order by depth desc)
               from anc) as "chapterPath",
            case when v_question_public.has_image then (
              select substring(tc.content from '/qimg/[A-Za-z0-9._-]+')
                from t_question tq join t_text_content tc on tc.id = tq.info_text_content_id
               where tq.id = v_question_public.id
            ) end as "imageUrl",
            case when v_question_public.has_image then (
              select string_agg(m[1], ',')
                from t_question tq join t_text_content tc on tc.id = tq.info_text_content_id,
                     regexp_matches(tc.content, '(/qimg/[A-Za-z0-9._-]+)', 'g') m
               where tq.id = v_question_public.id
            ) end as "imageUrls"
            """;

    /** 题干关键词搜索（pg_trgm 索引加速）；可按知识点过滤 */
    public Map<String, Object> search(String q, Integer kpId, int page, int size) {
        String kw = q == null ? "" : q.trim();
        if (kw.length() < 2 && kpId == null) {
            return Map.of("total", 0, "page", page, "size", size, "rows", List.of());
        }
        int offset = Math.max(0, (page - 1) * size);
        String like = "%" + escapeLike(kw) + "%";
        String kpFilter = kpId == null ? "" : " and (chapter_id = ? or id in (select qk.question_id from t_question_kp qk join t_knowledge_point kp on kp.id = qk.kp_id where qk.kp_id = ? and not kp.deleted))";
        List<Object> args = new ArrayList<>();
        args.add(like);
        if (kpId != null) {
            args.add(kpId);
            args.add(kpId);
        }

        Integer total = jdbc.queryForObject(
                "select count(*) from t_question where not deleted and review_status = 'ok' and stem ilike ? escape '\\'" + kpFilter,
                Integer.class, args.toArray());
        args.add(size);
        args.add(offset);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select " + COLS + " from v_question_public where review_status = 'ok' and stem ilike ? escape '\\'" + kpFilter
                        + " order by id limit ? offset ?", args.toArray());
        return Map.of("total", total == null ? 0 : total, "page", page, "size", size, "rows", rows);
    }

    private static String escapeLike(String kw) {
        return kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 某章节（含全部子孙）/ 课程 / 试卷 / 知识点下的题；id 用于单题练习（游客） */
    public Map<String, Object> page(Integer chapterId, String course, Integer paperId,
                                    Integer kpId, Integer questionId, Integer questionType,
                                    int page, int size) {
        int offset = Math.max(0, (page - 1) * size);
        List<Object> args = new ArrayList<>();
        String where = "where review_status = 'ok'";
        if (chapterId != null && chapterId < 0) {
            // 虚拟“综合题（未挂三级）”：一级直属题 + 二级非叶子章直属题
            int root = -chapterId - 100000;
            where += """
                     and chapter_id in (
                       select c.id from t_chapter c
                        where not c.deleted and (
                          c.id = ? or (c.parent_id = ? and c.level = 2
                            and exists (select 1 from t_chapter ch where ch.parent_id = c.id and not ch.deleted))))
                    """;
            args.add(root);
            args.add(root);
        } else if (chapterId != null) {
            // 与章节树保持同一口径：二级非叶子节点自身直属题已归入虚拟综合节点，仅二级节查子树时排除自身直属题
            where += """
                     and chapter_id in (
                       with recursive sub_raw as (
                         select id, level, true as is_root,
                                exists (select 1 from t_chapter ch where ch.parent_id = t_chapter.id and not ch.deleted) as has_children
                           from t_chapter where id = ? and not deleted
                         union all
                         select c.id, c.level, false as is_root, false as has_children
                           from t_chapter c join sub_raw s on c.parent_id = s.id where not c.deleted
                       ),
                       sub as (
                         select id from sub_raw where not (is_root and level = 2 and has_children)
                       ) select id from sub)
                    """;
            args.add(chapterId);
        }
        if (course != null && !course.isBlank()) {
            where += " and cat_l1 = ?";
            args.add(course);
        }
        if (paperId != null) {
            where += """
                     and id in (select question_id from exam_paper_question where paper_id = ? and is_active)
                    """;
            args.add(paperId);
        }
        if (kpId != null) {
            where += " and (chapter_id = ? or id in (select qk.question_id from t_question_kp qk join t_knowledge_point kp on kp.id = qk.kp_id where qk.kp_id = ? and not kp.deleted))";
            args.add(kpId);
            args.add(kpId);
        }
        if (questionId != null) {
            where += " and id = ?";
            args.add(questionId);
        }

        // 按题型筛选前先保留基础条件，用于返回各题型数量
        String baseWhere = where;
        List<Object> baseArgs = new ArrayList<>(args);
        if (questionType != null && questionType >= 1 && questionType <= 5) {
            where += " and question_type = ?";
            args.add(questionType);
        }

        List<Map<String, Object>> typeCounts = jdbc.queryForList(
                "select question_type as \"type\", count(*) as \"count\" from v_question_public "
                        + baseWhere + " group by question_type order by question_type",
                baseArgs.toArray());

        int total = deriveTotal(typeCounts, questionType);
        if (total == 0 || offset >= total) {
            return Map.of("total", total, "page", page, "size", size,
                    "rows", List.of(), "typeCounts", typeCounts);
        }

        // 真题按卷面顺序（参数化绑定 paperId，避免污染 SQL 执行计划缓存）；其他按 id
        String orderBy;
        if (paperId == null) {
            orderBy = " order by id ";
        } else {
            orderBy = " order by (select min(e.item_order) from exam_paper_question e"
                    + " where e.paper_id = ? and e.question_id = v_question_public.id and e.is_active)"
                    + " nulls last, id ";
            args.add(paperId);
        }
        args.add(size);
        args.add(offset);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select " + COLS + " from v_question_public " + where
                        + orderBy + " limit ? offset ?", args.toArray());

        return Map.of("total", total, "page", page, "size", size,
                "rows", rows, "typeCounts", typeCounts);
    }

    /** 由单次题型分布查询直接推导总题数，省去重复全表 count(*) 扫表 */
    private static int deriveTotal(List<Map<String, Object>> typeCounts, Integer questionType) {
        if (typeCounts == null || typeCounts.isEmpty()) {
            return 0;
        }
        boolean filterByType = questionType != null && questionType >= 1 && questionType <= 5;
        long sum = 0;
        for (Map<String, Object> row : typeCounts) {
            long cnt = row.get("count") instanceof Number n ? n.longValue() : 0L;
            if (!filterByType) {
                sum += cnt;
            } else if (row.get("type") instanceof Number t && t.intValue() == questionType) {
                return Math.toIntExact(cnt);
            }
        }
        return filterByType ? 0 : Math.toIntExact(sum);
    }

    /**
     * 一道题关联的考纲章节/讲义入口：
     * - L3 三级考点：sectionId=父级二级节，nodeId=自身三级节点（精准锚点）；
     * - L2 二级节：sectionId=自身二级节，nodeId=null（进入该节讲义，避免把一级章当 sectionId 导致 404）；
     * - L1 一级章：sectionId=null，nodeId=null，透传 courseCode 供前端跳转对应课程目录页。
     */
    public List<Map<String, Object>> kps(int questionId) {
        return jdbc.queryForList("""
                select c.id,
                       c.level,
                       case when c.level = 3 then c.id end as "nodeId",
                       case when c.level = 3 then c.parent_id when c.level = 2 then c.id end as "sectionId",
                       q.cat_l1 as "courseCode",
                       coalesce(c.code || ' ', '') || c.name as "title",
                       case when c.level = 3 then p.name when c.level = 2 then c.name end as "section",
                       c.code as "nodeCode",
                       c.name as "nodeName"
                  from t_question q
                  join t_chapter c on c.id = q.chapter_id and not c.deleted
                  left join t_chapter p on p.id = c.parent_id and not p.deleted
                 where q.id = ? and not q.deleted
                """, questionId);
    }
}
