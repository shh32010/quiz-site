package com.quiz.chapter;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 章节树与虚拟“综合题”节点单元测试：
 * 验证一级直属题 + 二级非叶子章直属题归入 -100000 - rootId 虚拟节点，且父级汇总与子树严格相等。
 */
class ChapterServiceTest {

    private static Chapter ch(int id, int subjectId, Integer parentId, String code, String name, int level, int order) {
        Chapter c = new Chapter();
        c.setId(id);
        c.setSubjectId(subjectId);
        c.setParentId(parentId);
        c.setCode(code);
        c.setName(name);
        c.setLevel((short) level);
        c.setItemOrder(order);
        c.setDeleted(false);
        return c;
    }

    @Test
    void treeAggregatesRootAndNonLeafDirectQuestionsIntoVirtualNode() {
        ChapterRepository repo = mock(ChapterRepository.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        // 构造树：一级章 10 (A1) -> 二级节 20 (A1-1.1, 含三级目 30) + 二级叶子节 21 (A1-1.2, 无三级目)
        when(repo.findByDeletedFalseOrderBySubjectIdAscItemOrderAscIdAsc()).thenReturn(List.of(
                ch(10, 4, null, "A1", "计算机基础", 1, 1),
                ch(20, 4, 10, "A1-1.1", "数制转换", 2, 1),
                ch(30, 4, 20, "A1-1.1.1", "二进制", 3, 1),
                ch(21, 4, 10, "A1-1.2", "信息编码", 2, 2)
        ));

        // 直属题量：一级章 10 有 5 道，非叶子二级节 20 有 7 道，三级叶子 30 有 12 道，二级叶子 21 有 8 道
        doAnswer(inv -> {
            RowCallbackHandler rch = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            int[][] data = {{10, 5}, {20, 7}, {30, 12}, {21, 8}};
            for (int[] pair : data) {
                when(rs.getInt("chapter_id")).thenReturn(pair[0]);
                when(rs.getInt("cnt")).thenReturn(pair[1]);
                rch.processRow(rs);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        ChapterService service = new ChapterService(repo, jdbc);
        List<ChapterNode> tree = service.tree(4);

        assertThat(tree).hasSize(1);
        ChapterNode root = tree.getFirst();
        // 总题数应为 5 + 7 + 12 + 8 = 32，不丢题且不重复计
        assertThat(root.questionCount()).isEqualTo(32);
        // 子节点包含：二级节 20(12题)、二级叶子节 21(8题)、虚拟综合题节点 -100010(5+7=12题)
        assertThat(root.children()).hasSize(3);

        ChapterNode virtualNode = root.children().get(2);
        assertThat(virtualNode.id()).isEqualTo(ChapterService.virtualId(10)).isEqualTo(-100010);
        assertThat(virtualNode.code()).isEqualTo("A1-综合");
        assertThat(virtualNode.level()).isEqualTo((short) 3);
        assertThat(virtualNode.questionCount()).isEqualTo(12);
    }

    @Test
    void virtualRootIdAndOneHandleVirtualAndNormalNodesSafely() {
        assertThat(ChapterService.virtualRootId(-100010)).isEqualTo(10);
        assertThat(ChapterService.virtualRootId(-100000)).isNull();
        assertThat(ChapterService.virtualRootId(10)).isNull();

        ChapterRepository repo = mock(ChapterRepository.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("from t_chapter where id = ?"), eq(10)))
                .thenReturn(List.of(Map.of("id", 10, "subjectId", 4, "code", "A1", "name", "计算机基础")));

        ChapterService service = new ChapterService(repo, jdbc);
        Map<String, Object> info = service.one(-100010);

        assertThat(info).isNotNull();
        assertThat(info.get("id")).isEqualTo(-100010);
        assertThat(info.get("parentId")).isEqualTo(10);
        assertThat(info.get("virtual")).isEqualTo(true);
        assertThat(info.get("code")).isEqualTo("A1-综合");
    }

    @Test
    void treeAllHasBoundedCacheableAndControllerFiltersSubjectInMemory() throws Exception {
        var method = ChapterService.class.getMethod("treeAll");
        var cacheable = method.getAnnotation(org.springframework.cache.annotation.Cacheable.class);
        assertThat(cacheable).isNotNull();
        assertThat(cacheable.value()).containsExactly("chapterTree");
        assertThat(cacheable.key()).isEqualTo("'all'");
        assertThat(cacheable.unless()).contains("isEmpty()");

        ChapterRepository repo = mock(ChapterRepository.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(repo.findByDeletedFalseOrderBySubjectIdAscItemOrderAscIdAsc()).thenReturn(List.of(
                ch(10, 4, null, "A1", "理论章", 1, 1),
                ch(20, 5, null, "S1", "实操章", 1, 1)
        ));
        doNothing().when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        ChapterService service = new ChapterService(repo, jdbc);
        ChapterController controller = new ChapterController(service);

        assertThat(controller.tree(4)).extracting(ChapterNode::code).containsExactly("A1");
        assertThat(controller.tree(9999)).isEmpty();
    }

    @Test
    void oneVirtualRequiresRootLevelAndHandlesNullCode() {
        ChapterRepository repo = mock(ChapterRepository.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        java.util.Map<String, Object> rowWithNullCode = new java.util.HashMap<>();
        rowWithNullCode.put("id", 10);
        rowWithNullCode.put("subjectId", 4);
        rowWithNullCode.put("code", null);
        rowWithNullCode.put("name", "无编号章");
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), eq(10))).thenReturn(List.of(rowWithNullCode));

        ChapterService service = new ChapterService(repo, jdbc);
        Map<String, Object> info = service.one(-100010);

        assertThat(sqlCaptor.getValue()).contains("level = 1");
        assertThat(info).isNotNull();
        assertThat(info.get("code")).isEqualTo("-综合");
    }
}
