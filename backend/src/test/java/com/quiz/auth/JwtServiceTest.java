package com.quiz.auth;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JWT 签发与解析服务单元测试：验证密钥长度强制校验、版本声明解析、篡改与过期拦截。
 */
class JwtServiceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void rejectsMissingOrShortSecret() {
        assertThatThrownBy(() -> new JwtService(null, 3600))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("quiz.jwt.secret");
        assertThatThrownBy(() -> new JwtService("too-short-secret", 3600))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32");
    }

    @Test
    void issuesAndParsesUserAndVersionClaimsAndRejectsTamperedOrExpiredTokens() {
        JwtService jwt = new JwtService(SECRET, 3600);
        UUID uid = UUID.randomUUID();

        User user = new User();
        user.setId(uid);
        user.setUsername("alice");
        user.setRole("admin");
        user.setTokenVersion(null);

        String tokenV0 = jwt.issue(user);
        JwtService.TokenInfo parsedV0 = jwt.parse(tokenV0);
        assertThat(parsedV0).isNotNull();
        assertThat(parsedV0.uid()).isEqualTo(uid);
        assertThat(parsedV0.role()).isEqualTo("admin");
        assertThat(parsedV0.version()).isEqualTo(0);

        String tokenV5 = jwt.issue(uid, "alice", "user", 5);
        JwtService.TokenInfo parsedV5 = jwt.parse(tokenV5);
        assertThat(parsedV5).isNotNull();
        assertThat(parsedV5.uid()).isEqualTo(uid);
        assertThat(parsedV5.role()).isEqualTo("user");
        assertThat(parsedV5.version()).isEqualTo(5);

        // 篡改载荷或使用不同密钥均返回 null
        String[] parts = tokenV5.split("\\.");
        String tampered = parts[0] + "." + parts[1] + ".invalidSig";
        assertThat(jwt.parse(tampered)).isNull();
        assertThat(jwt.parse("not-a-jwt")).isNull();
        assertThat(jwt.parse("")).isNull();

        JwtService otherKeyJwt = new JwtService("abcdef0123456789abcdef0123456789", 3600);
        assertThat(otherKeyJwt.parse(tokenV5)).isNull();

        // 已过期令牌解析返回 null
        JwtService expiredJwt = new JwtService(SECRET, -10);
        String expired = expiredJwt.issue(uid, "alice", "user", 1);
        assertThat(jwt.parse(expired)).isNull();
    }
}
