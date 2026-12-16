package dev.haytame.seatwise;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.haytame.seatwise.BoxOffice.BoxOfficeException;

/** REST API, live seat stream and the static web app, all on the JDK's built-in HTTP server. */
public final class ApiServer {

    private static final Pattern SHOW = Pattern.compile("/api/shows/([a-z0-9-]{1,40})(/holds|/stats|/stream)?");
    private static final Pattern HOLD = Pattern.compile("/api/holds/([A-Z0-9]{16})(/checkout)?");
    private static final int MAX_BODY = 4 * 1024;
    private static final int WRITES_PER_MINUTE = 40;
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8", "css", "text/css; charset=utf-8",
            "js", "application/javascript; charset=utf-8", "svg", "image/svg+xml",
            "png", "image/png", "ico", "image/x-icon", "json", "application/json");

    private final BoxOffice office;
    private final Path staticRoot;
    private final HttpServer http;
    private final SseHub hub = new SseHub();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, Deque<Long>> writesByClient = new ConcurrentHashMap<>();

    public ApiServer(BoxOffice office, String host, int port, Path staticRoot) throws IOException {
        this.office = office;
        this.staticRoot = staticRoot.toAbsolutePath().normalize();
        this.http = HttpServer.create(new InetSocketAddress(host, port), 0);
        http.createContext("/api/", this::api);
        http.createContext("/", this::staticFile);
        // Each live seat map holds a connection open, so use virtual threads rather than a small pool.
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        office.onChange(id -> hub.broadcast(id, "seats", seatsJson(id)));
    }

    public void start() {
        http.start();
        timer.scheduleAtFixedRate(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    public void stop() {
        timer.shutdownNow();
        hub.closeAll();
        http.stop(0);
    }

    public int port() { return http.getAddress().getPort(); }

    private long ticks;

    private void tick() {
        try {
            office.expireAll();
            if (++ticks % 8 == 0) {
                hub.heartbeat();
                long cutoff = System.currentTimeMillis() - 60_000;
                writesByClient.values().removeIf(q -> { synchronized (q) { return q.isEmpty() || q.peekLast() < cutoff; } });
            }
        } catch (RuntimeException e) {
            System.err.println("Timer failed: " + e);
        }
    }

    // ------------------------------------------------------------------ api

    private void api(HttpExchange ex) throws IOException {
        boolean streaming = false;
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            Matcher show = SHOW.matcher(path);
            Matcher hold = HOLD.matcher(path);

            if (path.equals("/api/health")) {
                json(ex, 200, Map.of("ok", true));
            } else if (path.equals("/api/shows") && method.equals("GET")) {
                List<Object> list = new ArrayList<>();
                for (Show s : office.shows()) list.add(showSummary(s));
                json(ex, 200, list);
            } else if (show.matches()) {
                String id = show.group(1);
                String sub = show.group(2);
                if (sub == null && method.equals("GET")) {
                    json(ex, 200, showDetail(office.show(id)));
                } else if ("/stream".equals(sub) && method.equals("GET")) {
                    office.show(id);
                    if (!hub.tryJoin()) throw new BoxOfficeException(503, "Too many live viewers right now.");
                    streaming = true;
                    hub.serve(ex, id, seatsJson(id));
                } else if ("/stats".equals(sub) && method.equals("GET")) {
                    json(ex, 200, stats(id));
                } else if ("/holds".equals(sub) && method.equals("POST")) {
                    limitWrites(ex);
                    Map<String, String> b = body(ex);
                    BoxOffice.Hold h = office.hold(id, b.get("seats"));
                    Show s = office.show(id);
                    long total = 0;
                    for (int i : h.seats()) total += s.priceOf(i);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("holdId", h.id());
                    m.put("seats", s.labels(h.seats()));
                    m.put("totalCents", total);
                    m.put("expiresAt", h.expiresAt().toEpochMilli());
                    m.put("serverNow", System.currentTimeMillis());
                    json(ex, 201, m);
                } else {
                    notAllowed(ex);
                }
            } else if (hold.matches()) {
                String id = hold.group(1);
                if (hold.group(2) == null && method.equals("DELETE")) {
                    office.release(id);
                    ex.sendResponseHeaders(204, -1);
                } else if (hold.group(2) != null && method.equals("POST")) {
                    limitWrites(ex);
                    BoxOffice.Order o = office.checkout(id, body(ex).get("name"));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", o.code());
                    m.put("show", office.show(o.showId()).title);
                    m.put("seats", o.seats());
                    m.put("name", o.name());
                    m.put("totalCents", o.totalCents());
                    json(ex, 201, m);
                } else {
                    notAllowed(ex);
                }
            } else {
                error(ex, 404, "Not found.");
            }
        } catch (BoxOfficeException e) {
            if (!streaming) error(ex, e.status, e.getMessage());
        } catch (IllegalArgumentException e) {
            error(ex, 400, "The request body must be a JSON object.");
        } catch (RuntimeException e) {
            System.err.println("Unexpected error: " + e);
            error(ex, 500, "Something went wrong on the server.");
        } finally {
            if (!streaming) ex.close();
        }
    }

    private Map<String, Object> showSummary(Show s) {
        BoxOffice.Snapshot snap = office.snapshot(s.id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id);
        m.put("title", s.title);
        m.put("subtitle", s.subtitle);
        m.put("venue", s.venue);
        m.put("startsAt", s.startsAt);
        m.put("fromCents", s.priceCents[Show.Tier.BALCONY.ordinal()]);
        m.put("free", snap.seats().chars().filter(c -> c == Show.FREE).count());
        m.put("capacity", s.capacity());
        return m;
    }

    private Map<String, Object> showDetail(Show s) {
        Map<String, Object> m = showSummary(s);
        m.put("rows", s.rows);
        m.put("perRow", s.perRow);
        List<String> rowTiers = new ArrayList<>();
        for (int r = 0; r < s.rows; r++) rowTiers.add(s.tierOfRow(r).name());
        m.put("rowTiers", rowTiers);
        Map<String, Object> prices = new LinkedHashMap<>();
        for (Show.Tier t : Show.Tier.values()) prices.put(t.name(), s.priceCents[t.ordinal()]);
        m.put("prices", prices);
        m.put("maxPerHold", BoxOffice.MAX_SEATS_PER_HOLD);
        BoxOffice.Snapshot snap = office.snapshot(s.id);
        m.put("seats", snap.seats());
        m.put("version", snap.version());
        m.put("viewers", hub.viewers(s.id));
        return m;
    }

    private String seatsJson(String showId) {
        BoxOffice.Snapshot snap = office.snapshot(showId);
        return Json.write(Map.of("seats", snap.seats(), "version", snap.version()));
    }

    private Map<String, Object> stats(String id) {
        BoxOffice.Stats st = office.stats(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capacity", st.capacity());
        m.put("sold", st.sold());
        m.put("held", st.held());
        m.put("free", st.free());
        m.put("revenueCents", st.revenueCents());
        m.put("onlineOrders", st.onlineOrders());
        m.put("viewers", hub.viewers(id));
        List<Object> tiers = new ArrayList<>();
        for (BoxOffice.TierStat t : st.tiers()) {
            tiers.add(Map.of("tier", t.tier().name(), "priceCents", t.priceCents(), "capacity", t.capacity(), "sold", t.sold()));
        }
        m.put("tiers", tiers);
        List<Object> recent = new ArrayList<>();
        for (BoxOffice.Order o : st.recent()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("code", o.code());
            r.put("name", maskName(o.name())); // the box office view is public in the demo
            r.put("seats", o.seats());
            r.put("totalCents", o.totalCents());
            r.put("at", o.createdAt().toEpochMilli());
            recent.add(r);
        }
        m.put("recent", recent);
        return m;
    }

    /** "Salma Bennani" -> "Salma B." */
    static String maskName(String name) {
        String[] parts = name.strip().split("\\s+");
        if (parts.length == 1) return parts[0];
        return parts[0] + " " + parts[parts.length - 1].charAt(0) + ".";
    }

    // ------------------------------------------------------------------ static files

    private void staticFile(HttpExchange ex) throws IOException {
        try (ex) {
            if (!ex.getRequestMethod().equals("GET") && !ex.getRequestMethod().equals("HEAD")) {
                notAllowed(ex);
                return;
            }
            String rel = ex.getRequestURI().getPath();
            if (rel.equals("/")) rel = "/index.html";
            Path file = staticRoot.resolve(rel.substring(1)).normalize();
            if (!file.startsWith(staticRoot) || !Files.isRegularFile(file)) {
                error(ex, 404, "Not found.");
                return;
            }
            String name = file.getFileName().toString();
            String type = TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1), "application/octet-stream");
            byte[] bytes = Files.readAllBytes(file);
            securityHeaders(ex);
            ex.getResponseHeaders().set("Content-Type", type);
            // Small files: always revalidate so a redeploy is never hidden behind a stale cached script.
            ex.getResponseHeaders().set("Cache-Control", name.endsWith(".svg") ? "public, max-age=86400" : "no-cache");
            if (ex.getRequestMethod().equals("HEAD")) {
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** A small per-client limit on bookings so one script cannot hold the whole hall. */
    private void limitWrites(HttpExchange ex) {
        String fwd = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        String client = fwd != null && !fwd.isBlank() ? fwd.split(",")[0].strip()
                : ex.getRemoteAddress().getAddress().getHostAddress();
        Deque<Long> q = writesByClient.computeIfAbsent(client, k -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() < now - 60_000) q.pollFirst();
            if (q.size() >= WRITES_PER_MINUTE) {
                throw new BoxOfficeException(429, "Too many requests. Wait a minute and try again.");
            }
            q.addLast(now);
        }
    }

    private static Map<String, String> body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new BoxOfficeException(413, "Request too large.");
            String s = new String(bytes, StandardCharsets.UTF_8);
            return s.isBlank() ? Map.of() : Json.readFlatObject(s);
        }
    }

    private static void securityHeaders(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "strict-origin-when-cross-origin");
        h.set("Content-Security-Policy",
                "default-src 'self'; style-src 'self' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; "
                        + "img-src 'self' data:; connect-src 'self'; frame-ancestors https://huggingface.co; base-uri 'none'");
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        securityHeaders(ex);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static void error(HttpExchange ex, int status, String message) throws IOException {
        json(ex, status, Map.of("error", message));
    }

    private static void notAllowed(HttpExchange ex) throws IOException {
        error(ex, 405, "Method not allowed.");
    }
}
