package com.quiz.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * 统一审计服务单元测试：验证 fail-closed 契约（缺少管理员身份或序列化失败直接抛出，绝不静默丢弃）。
 */
class AdminAuditServiceTest {

    @Test
    void rejectsNullAdminIdWithoutWritingAuditLog() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService service = new AdminAuditService(jdbc, new ObjectMapper());

        assertThatThrownBy(() -> service.record(null, "user.role", "user", "1", "测试", null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("管理员身份");
        verifyNoInteractions(jdbc);
    }

    @Test
    void throwsWhenSnapshotSerializationFailsInsteadOfDroppingSilently() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminAuditService service = new AdminAuditService(jdbc, new ObjectMapper());
        UUID adminId = UUID.randomUUID();

        // 构造无法被 Jackson 序列化的对象（无 getter 的空私有类或循环引用）
        Object unserializable = new Object() {
            @SuppressWarnings("unused")
            public Object getSelf() { return this; }
        };

        assertThatThrownBy(() -> service.record(adminId, "question.update", "question", "1", "测试", unserializable, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("序列化审计快照失败");
        verifyNoInteractions(jdbc);
    }
}
