package com.pm.proxy;

import com.pm.project.Reach;
import com.pm.proxy.RouteRegistry.Route;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.pm.proxy.HttpHead.*;
import static com.pm.proxy.HttpStreams.*;
import static com.pm.proxy.ProxyForwarder.*;
import static com.pm.proxy.ProxyPages.*;

/**
 * Rung 1 reverse proxy. Listens on {@code pm.proxy.port} (80, falling back to 7777) and
 * routes {@code <alias>.localhost} to whatever port that launch is listening on right now.
 * It reads only the request head to find the Host, then forwards raw bytes both ways — so
 * WebSockets, HMR, SSE and streaming pass through untouched. A bare {@code localhost} shows
 * an index of every named project.
 */
@Slf4j
@Component
public class LocalProxyServer {

    // How long an idle keep-alive connection waits for the next request before we close it.
;

    private final RouteRegistry routes;
    private final FirewallAllowedPorts firewallPorts;
    private final TunnelRegistry tunnels;

    @Value("${pm.proxy.enabled:true}")
    private boolean enabled;

    @Value("${pm.proxy.port:80}")
    private int preferredPort;

    @Value("${pm.proxy.fallback-port:7777}")
    private int fallbackPort;

    @Value("${pm.proxy.lan-port:7777}")
    private int lanPreferredPort;

    private static final int LAN_PORT_SCAN_TRIES = 20;

    // Primary listener: always localhost, serves <alias>.localhost + the index. Stable port.
    private volatile int boundPort = 0;
    private volatile boolean running = false;
    private volatile ServerSocket serverSocket;
    // Secondary listener: 0.0.0.0, only while a launch is shared over Wi-Fi. Serves <alias>.local.
    private volatile int lanPort = 0;
    private volatile ServerSocket lanSocket;
    private volatile Thread lanAcceptThread;
    private final Object bindLock = new Object();
    private ExecutorService pool;
    private Thread acceptThread;

    public LocalProxyServer(RouteRegistry routes, FirewallAllowedPorts firewallPorts, TunnelRegistry tunnels) {
        this.routes = routes;
        this.firewallPorts = firewallPorts;
        this.tunnels = tunnels;
    }

    /** The localhost port the proxy bound to (for {@code <alias>.localhost}), or 0 when not running. */
    public int getBoundPort() {
        return boundPort;
    }

    /** The LAN (0.0.0.0) port for {@code <alias>.local}, or 0 when nothing is shared over Wi-Fi. */
    public int getLanPort() {
        return lanPort;
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("Local named-address proxy disabled (pm.proxy.enabled=false)");
            return;
        }
        // Primary listener stays on localhost so <alias>.localhost keeps a stable port across shares.
        ServerSocket ss = tryBind("127.0.0.1", preferredPort);
        if (ss == null && fallbackPort != preferredPort) {
            ss = tryBind("127.0.0.1", fallbackPort);
        }
        if (ss == null) {
            log.warn("Local named-address proxy could not bind {} or {}; <alias>.localhost disabled",
                    preferredPort, fallbackPort);
            return;
        }
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;
        AtomicInteger seq = new AtomicInteger();
        this.pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "pm-proxy-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.acceptThread = new Thread(() -> acceptLoop(false), "pm-proxy-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
        String shown = boundPort == 80 ? "" : ":" + boundPort;
        log.info("Local named-address proxy listening on 127.0.0.1:{} — open http://localhost{} for the index",
                boundPort, shown);
        // Open the LAN listener too if a launch is already shared over Wi-Fi.
        refreshLanBinding();
    }

    @PreDestroy
    void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        try { if (lanSocket != null) lanSocket.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private ServerSocket tryBind(String host, int port) {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(host, port));
            return ss;
        } catch (IOException e) {
            log.debug("Proxy bind {}:{} failed: {}", host, port, e.getMessage());
            return null;
        }
    }

    /**
     * Opens the 0.0.0.0 LAN listener when any launch is shared over Wi-Fi, or closes it when none
     * are. The localhost listener is untouched, so {@code <alias>.localhost} keeps working. Called
     * at boot and after a launch's reach changes.
     */
    public void refreshLanBinding() {
        if (!running) return;
        synchronized (bindLock) {
            boolean want = routes.anySharedLan();
            if (want && lanSocket == null) openLan();
            else if (!want && lanSocket != null) closeLan();
        }
    }

    /**
     * Binds 0.0.0.0 for Wi-Fi sharing. Prefers a port that Windows Firewall already allows for any
     * program (so no admin is needed to add a rule); otherwise falls back to the preferred LAN port
     * (7777), scanning upward for a free one.
     */
    private void openLan() {
        java.util.Set<Integer> allowed = new java.util.LinkedHashSet<>(firewallPorts.get());
        java.util.LinkedHashSet<Integer> candidates = new java.util.LinkedHashSet<>(allowed);
        for (int i = 0; i < LAN_PORT_SCAN_TRIES; i++) candidates.add(lanPreferredPort + i);

        ServerSocket ss = null;
        int port = 0;
        boolean viaFirewall = false;
        for (int candidate : candidates) {
            if (candidate == boundPort) continue; // don't clash with the localhost listener
            ss = tryBind("0.0.0.0", candidate);
            if (ss != null) { port = candidate; viaFirewall = allowed.contains(candidate); break; }
        }
        if (ss == null) {
            log.warn("Could not bind a LAN proxy port near {}; Wi-Fi sharing unavailable", lanPreferredPort);
            return;
        }
        this.lanSocket = ss;
        this.lanPort = port;
        Thread t = new Thread(() -> acceptLoop(true), "pm-proxy-lan-accept");
        t.setDaemon(true);
        this.lanAcceptThread = t;
        t.start();
        if (viaFirewall) {
            log.info("Proxy LAN sharing on 0.0.0.0:{} (firewall-allowed port — no admin needed) — phones can reach http://<alias>.local:{}", port, port);
        } else {
            log.info("Proxy LAN sharing on 0.0.0.0:{} — phones can reach http://<alias>.local:{} (Windows Firewall may need to allow inbound on this port)", port, port);
        }
    }

    private void closeLan() {
        ServerSocket ss = this.lanSocket;
        this.lanSocket = null;
        this.lanPort = 0;
        this.lanAcceptThread = null;
        try { if (ss != null) ss.close(); } catch (IOException ignored) {}
        log.info("Proxy LAN sharing stopped");
    }

    private void acceptLoop(boolean lan) {
        while (running) {
            ServerSocket ss = lan ? lanSocket : serverSocket;
            if (ss == null) {
                if (lan) return; // LAN listener was closed — end this thread
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                continue;
            }
            try {
                Socket client = ss.accept();
                pool.submit(() -> handle(client));
            } catch (IOException e) {
                if (lan && lanSocket != ss) return; // our socket was swapped/closed — exit
                if (running && !ss.isClosed()) log.debug("Proxy accept error: {}", e.getMessage());
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setTcpNoDelay(true);
            // LAN clients only ever see launches explicitly shared over Wi-Fi; localhost sees all.
            boolean fromLan = !client.getInetAddress().isLoopbackAddress();
            InputStream in = client.getInputStream();
            byte[] head = HttpHead.readHead(in);
            if (head == null) { client.close(); return; }

            String host = HttpHead.parseHost(head);

            // Rung 3: public tunnel traffic arrives on the loopback listener carrying the
            // trycloudflare Host. Gate it by the share key before it can reach any launch.
            Optional<TunnelRegistry.Entry> tunnel = tunnels.lookup(host);
            if (tunnel.isPresent()) { handleTunnel(client, in, head, tunnel.get()); return; }
            // A tunnel-style host that isn't registered (stale/expired) must never see the index.
            if (host != null && host.endsWith(".trycloudflare.com")) { ProxyPages.serveOpaque(client); return; }

            String alias = HttpHead.aliasFromHost(host);

            if (alias == null) {
                // Never expose the project index over the LAN — it would name everything.
                if (fromLan) { ProxyPages.serveOpaque(client); return; }
                serveIndex(client);
                return;
            }
            if (fromLan) {
                Reach reach = routes.reachOf(alias).orElse(null);
                // Admission control: unknown and not-shared look identical, revealing nothing.
                if (reach == null || reach == Reach.LOCAL) { ProxyPages.serveOpaque(client); return; }
            }
            Optional<Integer> port = routes.resolvePort(alias);
            if (port.isEmpty()) {
                if (fromLan) { ProxyPages.serveOpaque(client); return; }
                serveUnavailable(client, alias);
                return;
            }
            proxyKeepAlive(client, in, head, requestHead -> {
                Optional<Integer> p = routes.resolvePort(alias);
                if (p.isPresent()) return p.get();
                if (fromLan) ProxyPages.serveOpaque(client); else ProxyPages.serveUnavailable(client, alias);
                return -1;
            });
        } catch (IOException e) {
            log.debug("Proxy handle error: {}", e.getMessage());
            closeQuietly(client);
        }
    }

    /**
     * Serves a public tunnel request. The link is gated by a secret key: on the first browser hit
     * the {@code ?key=} is swapped for an {@code HttpOnly} cookie (so assets and reloads keep
     * working without the key in every URL); webhooks/other methods pass the key each time. Without
     * a valid key the response is an opaque 404 that reveals nothing.
     */
    private void handleTunnel(Socket client, InputStream in, byte[] head, TunnelRegistry.Entry entry) {
        String[] rl = HttpHead.parseRequestLine(head);
        String method = rl[0];
        String target = rl[1];
        String cookieKey = HttpHead.parseCookie(head, "pm_share");
        String queryKey = HttpHead.queryParam(target, "key");
        boolean cookieValid = entry.key().equals(cookieKey);
        boolean queryValid = entry.key().equals(queryKey);

        if (!cookieValid && !queryValid) { ProxyPages.serveOpaque(client); return; }

        Optional<Integer> port = routes.resolvePort(entry.alias());
        if (port.isEmpty()) { ProxyPages.serveShareIdle(client); return; }

        // Browser first hit with the key: set the cookie and redirect to the clean URL.
        if (queryValid && !cookieValid && "GET".equalsIgnoreCase(method)) {
            redirectWithCookie(client, HttpHead.stripQueryParam(target, "key"), entry.key());
            return;
        }
        proxyKeepAlive(client, in, head, requestHead -> {
            // Re-gate every request on this reused connection; the cookie rides along automatically.
            String reqTarget = HttpHead.parseRequestLine(requestHead)[1];
            String ck = HttpHead.parseCookie(requestHead, "pm_share");
            String qk = HttpHead.queryParam(reqTarget, "key");
            if (!entry.key().equals(ck) && !entry.key().equals(qk)) { ProxyPages.serveOpaque(client); return -1; }
            Optional<Integer> p = routes.resolvePort(entry.alias());
            if (p.isEmpty()) { ProxyPages.serveShareIdle(client); return -1; }
            return p.get();
        });
    }

    // ---- static content -------------------------------------------------

    private void serveIndex(Socket client) {
        List<Route> list = routes.list();
        StringBuilder rows = new StringBuilder();
        if (list.isEmpty()) {
            rows.append("<tr><td colspan='4' class='muted'>No named projects yet.</td></tr>");
        }
        String suffix = boundPort == 80 ? "" : ":" + boundPort;
        for (Route r : list) {
            String url = "http://" + ProxyPages.esc(r.alias()) + ".localhost" + suffix;
            boolean up = r.port() != null;
            String portCell = up ? String.valueOf(r.port()) : "—";
            String link = up
                    ? "<a href='" + url + "'>" + ProxyPages.esc(r.alias()) + ".localhost</a>"
                    : "<span class='muted'>" + ProxyPages.esc(r.alias()) + ".localhost</span>";
            rows.append("<tr><td>").append(ProxyPages.esc(r.projectName()))
                    .append("<div class='sub'>").append(ProxyPages.esc(r.launchName())).append("</div></td>")
                    .append("<td>").append(link).append("</td>")
                    .append("<td><span class='badge ").append(r.status()).append("'>")
                    .append(r.status()).append("</span></td>")
                    .append("<td>").append(portCell).append("</td></tr>");
        }
        String html = "<!doctype html><html lang='en'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<title>Project Management — localhost</title><style>"
                + "body{font:14px/1.5 -apple-system,Segoe UI,Roboto,Arial,sans-serif;margin:2rem auto;max-width:760px;color:#1b1f24;padding:0 1rem}"
                + "h1{font-size:1.25rem;margin:0 0 .25rem}p.lead{color:#666;margin:0 0 1.5rem}"
                + "table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:.5rem .6rem;border-bottom:1px solid #eee;vertical-align:top}"
                + "th{font-size:.72rem;text-transform:uppercase;letter-spacing:.04em;color:#888}"
                + "a{color:#2563eb;text-decoration:none}a:hover{text-decoration:underline}"
                + ".sub{color:#999;font-size:.8rem}.muted{color:#999}"
                + ".badge{font-size:.7rem;padding:.1rem .4rem;border-radius:.3rem;background:#eee;color:#555}"
                + ".badge.RUNNING,.badge.ATTACHED{background:#dcfce7;color:#166534}"
                + ".badge.EXTERNAL{background:#fef9c3;color:#854d0e}"
                + "</style></head><body>"
                + "<h1>Every project, by name</h1>"
                + "<p class='lead'>Bookmark a name and it keeps working across restarts and port changes.</p>"
                + "<table><thead><tr><th>Project</th><th>Address</th><th>Status</th><th>Port</th></tr></thead>"
                + "<tbody>" + rows + "</tbody></table></body></html>";
        sendHtml(client, 200, "OK", html);
    }

}
