package com.pm.proxy;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class HttpHeadTest {

    private static byte[] head(String... lines) {
        return (String.join("\r\n", lines) + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String rewrite(byte[] head, int port) {
        return new String(HttpHead.rewriteHeadForUpstream(head, port), StandardCharsets.ISO_8859_1);
    }

    @Test
    void parsesHostWithoutPortAndLowercased() {
        assertThat(HttpHead.parseHost(head("GET / HTTP/1.1", "HOST: Shop.LocalHost:7777"))).isEqualTo("shop.localhost");
        assertThat(HttpHead.parseHost(head("GET / HTTP/1.1"))).isEmpty();
    }

    @Test
    void extractsAliasOnlyFromNamedHosts() {
        assertThat(HttpHead.aliasFromHost("shop.localhost")).isEqualTo("shop");
        assertThat(HttpHead.aliasFromHost("shop.local.")).isEqualTo("shop");
        assertThat(HttpHead.aliasFromHost("localhost")).isNull();
        assertThat(HttpHead.aliasFromHost("127.0.0.1")).isNull();
        assertThat(HttpHead.aliasFromHost(".localhost")).isNull();
        assertThat(HttpHead.aliasFromHost("example.com")).isNull();
    }

    @Test
    void readsAndStripsTheShareKey() {
        assertThat(HttpHead.queryParam("/a?x=1&key=abc", "key")).isEqualTo("abc");
        assertThat(HttpHead.queryParam("/a?key", "key")).isEmpty();
        assertThat(HttpHead.queryParam("/a", "key")).isNull();
        assertThat(HttpHead.stripQueryParam("/a?x=1&key=abc&y=2", "key")).isEqualTo("/a?x=1&y=2");
        assertThat(HttpHead.stripQueryParam("/a?key=abc", "key")).isEqualTo("/a");
        assertThat(HttpHead.parseCookie(head("GET / HTTP/1.1", "Cookie: a=1; pm_share=k9 ; b=2"), "pm_share"))
                .isEqualTo("k9");
        assertThat(HttpHead.parseRequestLine(head("POST /api/x?y=1 HTTP/1.1"))).containsExactly("POST", "/api/x?y=1");
    }

    @Test
    void normalRequestGetsUpstreamHostNoOriginAndConnectionClose() {
        String out = rewrite(head(
                "POST /api HTTP/1.1",
                "Host: shop.localhost",
                "Origin: http://shop.localhost",
                "Connection: keep-alive",
                "Keep-Alive: timeout=5",
                "Content-Length: 2"), 5173);

        assertThat(out).startsWith("POST /api HTTP/1.1\r\n")
                .contains("Host: 127.0.0.1:5173\r\n", "Content-Length: 2\r\n", "Connection: close\r\n\r\n")
                .doesNotContain("Origin", "keep-alive", "Keep-Alive", "shop.localhost");
    }

    @Test
    void webSocketUpgradeKeepsConnectionAndGetsMatchingOrigin() {
        String out = rewrite(head(
                "GET /hmr HTTP/1.1",
                "Host: shop.local:7777",
                "Origin: http://shop.local:7777",
                "Connection: Upgrade",
                "Upgrade: websocket"), 5173);

        assertThat(out).contains("Host: 127.0.0.1:5173", "Origin: http://127.0.0.1:5173",
                        "Connection: Upgrade", "Upgrade: websocket")
                .doesNotContain("Connection: close", "shop.local");
    }
}
