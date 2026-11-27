package com.quiz.admin;

/**
 * 管理后台列表查询共用工具：分页参数防溢出与 LIKE/ILIKE 关键词通配符转义。
 */
final class AdminQueryUtils {

    /** 页码上限：配合 size ≤ 200 保证 (page - 1) * size 不发生 int 溢出 */
    static final int MAX_PAGE = 100_000;

    private AdminQueryUtils() {
    }

    /** 规范化页码到 [1, MAX_PAGE] */
    static int clampPage(int page) {
        return Math.min(Math.max(page, 1), MAX_PAGE);
    }

    /** 生成「包含」匹配模式，转义 \ % _，避免用户输入被当作通配符 */
    static String likeContains(String keyword) {
        String escaped = keyword
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }
}
