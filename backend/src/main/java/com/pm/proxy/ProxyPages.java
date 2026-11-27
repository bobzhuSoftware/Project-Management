package com.pm.proxy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static com.pm.proxy.HttpStreams.*;

/** The proxy's own responses: share redirects and the small HTML status pages. */
final class ProxyPages {

    private ProxyPages() {}

    static void redirectWithCookie(Socket client, String location, String key) {
        try {
            String header = "HTTP/1.1 302 Found\r\n"
                    + "Location: " + location + "\r\n"
                    + "Set-Cookie: pm_share=" + key + "; Path=/; HttpOnly; SameSite=Lax; Secure\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = client.getOutputStream();
            out.write(header.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        } catch (IOException ignored) {
        } finally {
            closeQuietly(client);
        }
    }

    /** Shown when the key is valid but the shared launch isn't listening right now. */
    static void serveShareIdle(Socket client) {
        String html = "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<title>Not running</title><style>"
                + "body{font:14px/1.6 -apple-system,Segoe UI,Roboto,Arial,sans-serif;margin:4rem auto;max-width:480px;color:#1b1f24;padding:0 1rem}"
                + "</style></head><body><h1>Nothing is running here yet</h1>"
                + "<p>This shared app isn't listening right now. Try again once it's started.</p></body></html>";
        sendHtml(client, 503, "Service Unavailable", html);
    }

    static void serveUnavailable(Socket client, String alias) {
        String html = "<!doctype html><html><head><meta charset='utf-8'>"
                + "<title>Not reachable</title><style>"
                + "body{font:14px/1.6 -apple-system,Segoe UI,Roboto,Arial,sans-serif;margin:4rem auto;max-width:520px;color:#1b1f24;padding:0 1rem}"
                + "code{background:#f3f4f6;padding:.1rem .35rem;border-radius:.25rem}</style></head><body>"
                + "<h1>Nothing is answering here yet</h1>"
                + "<p><code>" + esc(alias) + ".localhost</code> isn't a running project right now — "
                + "it may be stopped, or the name doesn't exist.</p></body></html>";
        sendHtml(client, 502, "Bad Gateway", html);
    }

    /** Identical opaque response for unknown and not-shared hosts over the LAN — names nothing. */
    static void serveOpaque(Socket client) {
        sendHtml(client, 404, "Not Found",
                "<!doctype html><html><head><meta charset='utf-8'><title>404</title></head>"
                        + "<body></body></html>");
    }

    static void sendHtml(Socket client, int status, String reason, String html) {
        try {
            byte[] body = html.getBytes(StandardCharsets.UTF_8);
            String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                    + "Content-Type: text/html; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = client.getOutputStream();
            out.write(header.getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        } catch (IOException ignored) {
        } finally {
            closeQuietly(client);
        }
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
