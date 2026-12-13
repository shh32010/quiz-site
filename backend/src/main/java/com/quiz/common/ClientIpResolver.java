package com.quiz.common;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 可信代理客户端 IP 解析工具：
 * 仅当底层 TCP 连接来自本机环回地址（同机 Nginx 反代）时才采信 X-Real-IP，
 * 否则忽略代理头并直接返回连接真实 remoteAddr，防止直连绕过伪造限流键。
 */
public final class ClientIpResolver {

    private static final int MAX_IP_LENGTH = 64;

    private ClientIpResolver() {}

    public static String resolve(HttpServletRequest request, String fallback) {
        if (request == null) {
            return fallback;
        }
        String remote = request.getRemoteAddr();
        String cleanRemote = remote == null ? "" : remote.trim();
        if (isTrustedLoopback(cleanRemote)) {
            String real = request.getHeader("X-Real-IP");
            if (real != null && !real.isBlank()) {
                return truncate(real.trim());
            }
        }
        return cleanRemote.isEmpty() ? fallback : truncate(cleanRemote);
    }

    private static boolean isTrustedLoopback(String ip) {
        return "127.0.0.1".equals(ip)
                || "::1".equals(ip)
                || "0:0:0:0:0:0:0:1".equals(ip);
    }

    private static String truncate(String ip) {
        return ip.length() > MAX_IP_LENGTH ? ip.substring(0, MAX_IP_LENGTH) : ip;
    }
}
