package com.quiz.paper;

import org.junit.jupiter.api.Test;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真题服务单元测试：验证移除同类自调用无效缓存且 detail 正常聚合卷面与分节。
 */
class PaperServiceTest {

    @Test
    void sectionsHelperIsPrivateWithoutIneffectiveSelfInvocationCacheable() throws Exception {
        Method sections = PaperService.class.getDeclaredMethod("sections", int.class);
        assertThat(Modifier.isPrivate(sections.getModifiers())).isTrue();
        assertThat(sections.getAnnotation(Cacheable.class)).isNull();
    }

    @Test
    void detailReturnsPaperAndSections() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("from t_exam_paper p"), eq(280)))
                .thenReturn(List.of(Map.of("id", 280, "name", "2025 真题")));
        when(jdbc.queryForList(contains("group by e.section_no"), eq(280)))
                .thenReturn(List.of(Map.of("sectionNo", 1, "sectionName", "单选题", "available", 50)));

        PaperService service = new PaperService(jdbc);
        Map<String, Object> res = service.detail(280);

        assertThat(res).isNotNull();
        assertThat(res).containsKeys("paper", "sections");
    }
}
