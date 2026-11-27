package com.quiz.admin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 后台查询工具单测：分页防溢出与 ILIKE 通配符转义 */
class AdminQueryUtilsTest {

    @Test
    void clampsPageIntoSafeRangeToPreventOffsetOverflow() {
        assertThat(AdminQueryUtils.clampPage(-5)).isEqualTo(1);
        assertThat(AdminQueryUtils.clampPage(0)).isEqualTo(1);
        assertThat(AdminQueryUtils.clampPage(42)).isEqualTo(42);
        assertThat(AdminQueryUtils.clampPage(Integer.MAX_VALUE)).isEqualTo(AdminQueryUtils.MAX_PAGE);
        // 上限页 × 最大 size 不得溢出
        assertThat((long) (AdminQueryUtils.MAX_PAGE - 1) * 200).isLessThan(Integer.MAX_VALUE);
    }

    @Test
    void escapesLikeWildcardsInKeyword() {
        assertThat(AdminQueryUtils.likeContains("100%")).isEqualTo("%100\\%%");
        assertThat(AdminQueryUtils.likeContains("a_b")).isEqualTo("%a\\_b%");
        assertThat(AdminQueryUtils.likeContains("c:\\x")).isEqualTo("%c:\\\\x%");
        assertThat(AdminQueryUtils.likeContains("二进制")).isEqualTo("%二进制%");
    }
}
