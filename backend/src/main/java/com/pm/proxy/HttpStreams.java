package com.pm.proxy;

import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static com.pm.proxy.HttpHead.*;

/** Copying HTTP bodies and raw bytes between sockets, plus quiet socket shutdown. */
@Slf4j
final class HttpStreams {

    private HttpStreams() {}

    static void copyExact(InputStream from, OutputStream to, long n) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        long remaining = n;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int read = from.read(buffer, 0, want);
            if (read == -1) break;
            to.write(buffer, 0, read);
            remaining -= read;
        }
        to.flush();
    }

    /** Copies a chunked body verbatim (both sides speak chunked) while parsing sizes to find its end. */
    static void copyChunkedBody(InputStream from, OutputStream to) throws IOException {
        while (true) {
            ByteArrayOutputStream line = new ByteArrayOutputStream(16);
            int b;
            while ((b = from.read()) != -1) {
                line.write(b);
                if (b == '\n') break;
            }
            if (b == -1) { to.flush(); return; }
            to.write(line.toByteArray());
            String sizeLine = line.toString(StandardCharsets.ISO_8859_1).trim();
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi).trim();
            int size;
            try { size = Integer.parseInt(sizeLine, 16); }
            catch (NumberFormatException e) { to.flush(); return; }
            if (size == 0) {
                // Trailer headers up to and including the terminating blank line.
                int prev = -1, cur;
                while ((cur = from.read()) != -1) {
                    to.write(cur);
                    if (prev == '\n' && cur == '\n') break;
                    if (cur == '\n' && prev == '\r') { prev = cur; continue; }
                    prev = cur;
                }
                to.flush();
                return;
            }
            copyExact(from, to, size + 2L); // chunk data plus its trailing CRLF
        }
    }

    /** Re-frames a connection-delimited upstream body as chunked so the client stays keep-alive. */
    static void reChunkToClient(InputStream from, OutputStream to) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        int n;
        while ((n = from.read(buffer)) != -1) {
            to.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            to.write(buffer, 0, n);
            to.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            to.flush();
        }
        to.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        to.flush();
    }

    static void pump(InputStream from, OutputStream to) {
        byte[] buffer = new byte[16 * 1024];
        try {
            int n;
            while ((n = from.read(buffer)) != -1) {
                to.write(buffer, 0, n);
                to.flush();
            }
        } catch (IOException ignored) {
            // Either side closed — normal for keep-alive / websocket teardown.
        }
    }

    static void pump(InputStream from, Socket toSocket) {
        try {
            pump(from, toSocket.getOutputStream());
        } catch (IOException ignored) {}
    }

    static void shutdownOutput(Socket s) {
        try { if (!s.isClosed() && !s.isOutputShutdown()) s.shutdownOutput(); } catch (IOException ignored) {}
    }

    static void closeQuietly(Socket s) {
        try { if (s != null && !s.isClosed()) s.close(); } catch (IOException ignored) {}
    }
}
