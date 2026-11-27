package com.pm.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Pure helpers for parsing and rewriting HTTP/1.1 request heads (ISO-8859-1 bytes up to the blank line). */
final class HttpHead {

    private HttpHead() {}

    static final int MAX_HEADER_BYTES = 64 * 1024;

    static final byte[] HEADER_END = {'\r', '\n', '\r', '\n'};

    /** {@code [method, target]} from the request line, defaulting to {@code ["GET", "/"]}. */
    static String[] parseRequestLine(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        int eol = text.indexOf("\r\n");
        String line = eol >= 0 ? text.substring(0, eol) : text;
        String[] parts = line.split(" ");
        if (parts.length < 2) return new String[]{"GET", "/"};
        return new String[]{parts[0], parts[1]};
    }

    static String queryParam(String target, String name) {
        int q = target.indexOf('?');
        if (q < 0) return null;
        for (String pair : target.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (k.equals(name)) return eq >= 0 ? pair.substring(eq + 1) : "";
        }
        return null;
    }

    static String stripQueryParam(String target, String name) {
        int q = target.indexOf('?');
        if (q < 0) return target;
        String path = target.substring(0, q);
        StringBuilder kept = new StringBuilder();
        for (String pair : target.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (k.equals(name)) continue;
            if (kept.length() > 0) kept.append('&');
            kept.append(pair);
        }
        return kept.length() > 0 ? path + "?" + kept : path;
    }

    static String parseCookie(byte[] head, String name) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        for (String line : text.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("cookie")) {
                for (String pair : line.substring(colon + 1).split(";")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0 && pair.substring(0, eq).trim().equals(name)) {
                        return pair.substring(eq + 1).trim();
                    }
                }
            }
        }
        return null;
    }

    static String parseHost(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        for (String line : text.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("host")) {
                String host = line.substring(colon + 1).trim();
                int portSep = host.lastIndexOf(':');
                if (portSep > 0 && host.indexOf(']') < 0) host = host.substring(0, portSep);
                return host.toLowerCase();
            }
        }
        return "";
    }

    /**
     * Rewrites the request head's Host to the upstream's own origin and DROPS the {@code Origin}
     * header on the loopback leg. Rewriting Host satisfies dev-server host checks (Vite
     * {@code server.allowedHosts}, webpack, …). Dropping Origin makes the upstream treat the
     * request as non-CORS (same-origin), so it never rejects requests that arrived via
     * {@code <alias>.localhost}, {@code <alias>.local}, or a public tunnel — regardless of which
     * exact origin its CORS allowlist trusts (many apps trust only one, e.g.
     * {@code http://127.0.0.1:5173}, so rewriting Origin to a guessed {@code 127.0.0.1:<port>}
     * still failed). The real browser request is same-origin through the proxy, so it needs no
     * CORS response headers. WebSocket handshakes keep an Origin matching the rewritten Host so
     * dev-server upgrade origin checks still pass.
     *
     * <p>Also forces {@code Connection: close} on the request sent to the <em>upstream</em> so each
     * upstream exchange is self-contained (the upstream closes after its response, cleanly delimiting
     * it). This is the loopback leg only and does not affect the client: {@link ProxyForwarder#proxyKeepAlive}
     * keeps the client connection alive and re-parses/rewrites every request head, so the CORS and
     * host-check fix holds without the client paying a reconnect per request. WebSocket upgrades are
     * exempt so HMR/live-reload keep their long-lived connection.
     */
    static byte[] rewriteHeadForUpstream(byte[] head, int port) {
        String origin = "http://127.0.0.1:" + port;
        String text = new String(head, StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n", -1);

        boolean upgrade = false;
        for (String line : lines) {
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String name = line.substring(0, c).trim();
            String val = line.substring(c + 1).trim();
            if (name.equalsIgnoreCase("upgrade") && !val.isEmpty()) upgrade = true;
            if (name.equalsIgnoreCase("connection") && val.toLowerCase().contains("upgrade")) upgrade = true;
        }

        List<String> out = new ArrayList<>(lines.length + 1);
        boolean inHeaders = true;
        boolean injected = false;
        for (String line : lines) {
            if (inHeaders && line.isEmpty()) {
                if (!upgrade && !injected) { out.add("Connection: close"); injected = true; }
                inHeaders = false;
                out.add(line);
                continue;
            }
            if (inHeaders) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim();
                    if (name.equalsIgnoreCase("host")) { out.add("Host: 127.0.0.1:" + port); continue; }
                    // Drop Origin for normal requests (upstream sees non-CORS); keep it, matching
                    // the rewritten Host, only for WebSocket upgrades so HMR origin checks pass.
                    if (name.equalsIgnoreCase("origin")) { if (upgrade) out.add("Origin: " + origin); continue; }
                    if (!upgrade && (name.equalsIgnoreCase("connection")
                            || name.equalsIgnoreCase("keep-alive")
                            || name.equalsIgnoreCase("proxy-connection"))) { continue; }
                }
            }
            out.add(line);
        }
        return String.join("\r\n", out).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Returns the alias for an {@code <alias>.localhost} / {@code <alias>.local} host, or null. */
    static String aliasFromHost(String host) {
        if (host == null) return null;
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.equals("localhost") || host.equals("127.0.0.1")) return null;
        if (host.endsWith(".localhost")) {
            String alias = host.substring(0, host.length() - ".localhost".length());
            return alias.isBlank() ? null : alias;
        }
        if (host.endsWith(".local")) {
            String alias = host.substring(0, host.length() - ".local".length());
            return alias.isBlank() ? null : alias;
        }
        return null;
    }

    /** Reads bytes up to and including the blank line that ends the request head. */
    static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int matched = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            matched = (b == HEADER_END[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == HEADER_END.length) return buf.toByteArray();
            if (buf.size() > MAX_HEADER_BYTES) return null;
        }
        return buf.size() > 0 ? buf.toByteArray() : null;
    }

    /** Rewrites a response head: normalises to HTTP/1.1, drops hop-by-hop headers, sets framing. */
    static byte[] rewriteResponseHead(byte[] head, boolean keepAlive, boolean reChunk) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n", -1);
        java.util.List<String> out = new java.util.ArrayList<>(lines.length + 2);
        boolean inHeaders = true;
        boolean injected = false;
        boolean first = true;
        for (String line : lines) {
            if (first) {
                out.add(line.startsWith("HTTP/1.0") ? "HTTP/1.1" + line.substring("HTTP/1.0".length()) : line);
                first = false;
                continue;
            }
            if (inHeaders && line.isEmpty()) {
                if (!injected) {
                    out.add("Connection: " + (keepAlive ? "keep-alive" : "close"));
                    if (reChunk) out.add("Transfer-Encoding: chunked");
                    injected = true;
                }
                inHeaders = false;
                out.add(line);
                continue;
            }
            if (inHeaders) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim();
                    if (name.equalsIgnoreCase("connection")
                            || name.equalsIgnoreCase("keep-alive")
                            || name.equalsIgnoreCase("proxy-connection")) continue;
                }
            }
            out.add(line);
        }
        return String.join("\r\n", out).getBytes(StandardCharsets.ISO_8859_1);
    }

    static boolean isWebSocketUpgrade(byte[] head) {
        String upgrade = headerValue(head, "upgrade");
        if (upgrade != null && !upgrade.isBlank()) return true;
        return headerHasToken(head, "connection", "upgrade");
    }

    static int parseStatusCode(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        int eol = text.indexOf("\r\n");
        String line = eol >= 0 ? text.substring(0, eol) : text;
        String[] parts = line.split(" ");
        if (parts.length < 2) return 0;
        try { return Integer.parseInt(parts[1]); } catch (NumberFormatException e) { return 0; }
    }

    static String headerValue(byte[] head, String name) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        for (String line : text.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    static boolean headerHasToken(byte[] head, String name, String token) {
        String value = headerValue(head, name);
        if (value == null) return false;
        for (String part : value.split(",")) {
            if (part.trim().equalsIgnoreCase(token)) return true;
        }
        return false;
    }

    static long headerLong(byte[] head, String name, long fallback) {
        String value = headerValue(head, name);
        if (value == null) return fallback;
        try { return Long.parseLong(value.trim()); } catch (NumberFormatException e) { return fallback; }
    }
}
