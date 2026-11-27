package com.pm.proxy;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

import static com.pm.proxy.HttpHead.*;
import static com.pm.proxy.HttpStreams.*;

/**
 * Forwards one client connection to a local upstream: keeps the client connection alive across
 * requests, rewrites each request / response head, and switches to a raw byte pump for upgrades.
 */
@Slf4j
final class ProxyForwarder {

    private ProxyForwarder() {}

    static final int UPSTREAM_CONNECT_TIMEOUT_MS = 3000;

    static final int KEEPALIVE_IDLE_MS = 30_000;

    /** Resolves the live upstream port for a request head, or writes a terminal response and returns -1. */
    @FunctionalInterface
    interface UpstreamResolver {
        int resolve(byte[] head) throws IOException;
    }

    enum Exchange { KEEP_ALIVE, CLOSE }

    /**
     * Proxies one client connection, keeping it alive across requests so the client (a browser, a
     * phone hitting {@code <alias>.local}, or cloudflared) reuses a single TCP connection for many
     * assets instead of reconnecting per request. Every request head is re-parsed and its
     * Host/Origin rewritten for the upstream, so the CORS/host-check fix that previously required
     * {@code Connection: close} on the client leg still holds — without paying a reconnect each time.
     */
    static void proxyKeepAlive(Socket client, InputStream clientIn, byte[] firstHead, UpstreamResolver resolver) {
        OutputStream clientOut;
        try { clientOut = client.getOutputStream(); }
        catch (IOException e) { HttpStreams.closeQuietly(client); return; }
        byte[] head = firstHead;
        try {
            while (head != null) {
                int port = resolver.resolve(head);
                if (port <= 0) return; // resolver already wrote a terminal response and closed the socket
                if (proxyExchange(client, clientIn, clientOut, head, port) != Exchange.KEEP_ALIVE) return;
                try { client.setSoTimeout(KEEPALIVE_IDLE_MS); } catch (IOException ignored) {}
                head = HttpHead.readHead(clientIn);
                try { client.setSoTimeout(0); } catch (IOException ignored) {}
            }
        } catch (IOException e) {
            log.debug("Proxy keep-alive ended: {}", e.getMessage());
        } finally {
            closeQuietly(client);
        }
    }

    /** Performs one request/response against the upstream. Returns whether the client may be reused. */
    static Exchange proxyExchange(Socket client, InputStream clientIn, OutputStream clientOut, byte[] head, int port) {
        boolean webSocket = HttpHead.isWebSocketUpgrade(head);
        boolean headMethod = "HEAD".equalsIgnoreCase(HttpHead.parseRequestLine(head)[0]);
        boolean clientWantsClose = HttpHead.headerHasToken(head, "connection", "close");
        Socket upstream = new Socket();
        try {
            upstream.connect(new InetSocketAddress("127.0.0.1", port), UPSTREAM_CONNECT_TIMEOUT_MS);
            upstream.setTcpNoDelay(true);
            OutputStream upOut = upstream.getOutputStream();
            InputStream upIn = upstream.getInputStream();
            // Rewrite Host to the upstream origin and drop Origin so dev-server host checks pass and
            // strict server-side CORS allowlists accept traffic via <alias>.localhost/.local/tunnel.
            upOut.write(HttpHead.rewriteHeadForUpstream(head, port));
            forwardRequestBody(clientIn, upOut, head);
            upOut.flush();

            if (webSocket) {
                rawBidirectionalPump(client, clientIn, upstream);
                return Exchange.CLOSE;
            }

            byte[] respHead = HttpHead.readHead(upIn);
            if (respHead == null) return Exchange.CLOSE;
            boolean keepAlive = !clientWantsClose;
            writeResponse(clientOut, respHead, upIn, headMethod, keepAlive);
            return keepAlive ? Exchange.KEEP_ALIVE : Exchange.CLOSE;
        } catch (IOException e) {
            log.debug("Proxy upstream 127.0.0.1:{} error: {}", port, e.getMessage());
            return Exchange.CLOSE;
        } finally {
            closeQuietly(upstream);
        }
    }

    /**
     * Streams the upstream response to the client, keeping the client connection alive. A response
     * that already delimits its body (Content-Length or chunked) is forwarded verbatim; one that
     * relied on connection-close to signal its end is re-framed as {@code chunked} so the client
     * still knows where it ends without the connection closing. Nothing is buffered, so streaming
     * (SSE, large downloads) is preserved.
     */
    static void writeResponse(OutputStream clientOut, byte[] respHead, InputStream upIn,
                               boolean headMethod, boolean keepAlive) throws IOException {
        int status = HttpHead.parseStatusCode(respHead);
        boolean chunked = HttpHead.headerHasToken(respHead, "transfer-encoding", "chunked");
        long contentLength = HttpHead.headerLong(respHead, "content-length", -1);
        boolean noBody = headMethod || status == 204 || status == 304 || (status >= 100 && status < 200);
        boolean reChunk = !noBody && !chunked && contentLength < 0;

        clientOut.write(HttpHead.rewriteResponseHead(respHead, keepAlive, reChunk));
        if (noBody) { clientOut.flush(); return; }
        if (chunked) {
            copyChunkedBody(upIn, clientOut);
        } else if (contentLength >= 0) {
            copyExact(upIn, clientOut, contentLength);
        } else {
            reChunkToClient(upIn, clientOut);
        }
        clientOut.flush();
    }

    /** Forwards a request body to the upstream, delimited by Content-Length or chunked framing. */
    static void forwardRequestBody(InputStream clientIn, OutputStream upOut, byte[] head) throws IOException {
        if (HttpHead.headerHasToken(head, "transfer-encoding", "chunked")) {
            copyChunkedBody(clientIn, upOut);
        } else {
            long len = HttpHead.headerLong(head, "content-length", 0);
            if (len > 0) HttpStreams.copyExact(clientIn, upOut, len);
        }
    }

    /** Bidirectional raw byte HttpStreams.pump for WebSocket/HMR upgrades (request head already sent upstream). */
    static void rawBidirectionalPump(Socket client, InputStream clientIn, Socket upstream) {
        Thread c2u = new Thread(() -> {
            pump(clientIn, upstream);
            shutdownOutput(upstream);
        }, "pm-proxy-c2u");
        c2u.setDaemon(true);
        c2u.start();
        try {
            pump(upstream.getInputStream(), client.getOutputStream());
        } catch (IOException ignored) {
        }
        shutdownOutput(client);
        try { c2u.join(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
