package com.quiz.common;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * 可信代理客户端 IP 解析测试：仅来自本机环回地址的请求才采信 X-Real-IP，其余场景忽略代理头防伪造。
 */
class ClientIpResolverTest {

    @Test
    void trustsXRealIpOnlyFromLoopbackRemoteAddr() {
        HttpServletRequest ipv4Proxy = mock(HttpServletRequest.class);
        when(ipv4Proxy.getRemoteAddr()).thenReturn("127.0.0.1");
        when(ipv4Proxy.getHeader("X-Real-IP")).thenReturn(" 203.0.113.10 ");
        assertThat(ClientIpResolver.resolve(ipv4Proxy, "unknown")).isEqualTo("203.0.113.10");

        HttpServletRequest ipv6Proxy = mock(HttpServletRequest.class);
        when(ipv6Proxy.getRemoteAddr()).thenReturn("::1");
        when(ipv6Proxy.getHeader("X-Real-IP")).thenReturn("198.51.100.2");
        assertThat(ClientIpResolver.resolve(ipv6Proxy, "unknown")).isEqualTo("198.51.100.2");

        HttpServletRequest fullIpv6Proxy = mock(HttpServletRequest.class);
        when(fullIpv6Proxy.getRemoteAddr()).thenReturn("0:0:0:0:0:0:0:1");
        when(fullIpv6Proxy.getHeader("X-Real-IP")).thenReturn("198.51.100.3");
        assertThat(ClientIpResolver.resolve(fullIpv6Proxy, "unknown")).isEqualTo("198.51.100.3");
    }

    @Test
    void ignoresSpoofedXRealIpFromNonLoopbackRemoteAddrAndRespectsFallbackAndLength() {
        HttpServletRequest spoofed = mock(HttpServletRequest.class);
        when(spoofed.getRemoteAddr()).thenReturn("198.51.100.99");
        when(spoofed.getHeader("X-Real-IP")).thenReturn("10.0.0.1");
        assertThat(ClientIpResolver.resolve(spoofed, "unknown")).isEqualTo("198.51.100.99");

        HttpServletRequest blankXReal = mock(HttpServletRequest.class);
        when(blankXReal.getRemoteAddr()).thenReturn("127.0.0.1");
        when(blankXReal.getHeader("X-Real-IP")).thenReturn("   ");
        assertThat(ClientIpResolver.resolve(blankXReal, "unknown")).isEqualTo("127.0.0.1");

        HttpServletRequest tooLong = mock(HttpServletRequest.class);
        when(tooLong.getRemoteAddr()).thenReturn("127.0.0.1");
        when(tooLong.getHeader("X-Real-IP")).thenReturn("x".repeat(80));
        assertThat(ClientIpResolver.resolve(tooLong, "")).hasSize(64);

        assertThat(ClientIpResolver.resolve(null, "unknown")).isEqualTo("unknown");
    }
}
