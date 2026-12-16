package dev.haytame.seatwise;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.haytame.seatwise.BoxOffice.BoxOfficeException;

/** Plain-JDK test runner, so the project builds with nothing but `javac`. */
public final class SeatwiseTests {

    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        run("a hold marks seats and blocks other buyers", SeatwiseTests::holdBlocksOthers);
        run("a hold is all or nothing", SeatwiseTests::holdIsAllOrNothing);
        run("bad seat requests are rejected", SeatwiseTests::rejectsBadInput);
        run("holds expire and free their seats", SeatwiseTests::holdsExpire);
        run("checkout sells the seats at tier prices", SeatwiseTests::checkoutSells);
        run("checkout after expiry fails and releases", SeatwiseTests::checkoutAfterExpiry);
        run("releasing a hold frees the seats", SeatwiseTests::releaseFrees);
        run("ticket names are validated", SeatwiseTests::nameValidation);
        run("64 threads racing for one seat: exactly one wins", SeatwiseTests::raceForOneSeat);
        run("stats always add up", SeatwiseTests::statsAddUp);
        run("names are masked in the public box office", SeatwiseTests::masksNames);
        run("HTTP API: hold, checkout, stats, errors", SeatwiseTests::httpRoundTrip);
        run("live stream pushes seat changes", SeatwiseTests::liveStream);
        run("static files cannot escape their folder", SeatwiseTests::staticTraversal);
        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ domain

    static void holdBlocksOthers() {
        BoxOffice o = office();
        o.hold("t", "C7,C8");
        expectError(409, () -> o.hold("t", "C8,C9"));
        check(o.snapshot("t").seats().charAt(idx("C7")) == 'H', "C7 should be held");
    }

    static void holdIsAllOrNothing() {
        BoxOffice o = office();
        o.hold("t", "A2");
        expectError(409, () -> o.hold("t", "A1,A2,A3"));
        String seats = o.snapshot("t").seats();
        check(seats.charAt(idx("A1")) == 'F' && seats.charAt(idx("A3")) == 'F', "A1 and A3 must stay free");
    }

    static void rejectsBadInput() {
        BoxOffice o = office();
        expectError(422, () -> o.hold("t", ""));
        expectError(422, () -> o.hold("t", "Z99"));
        expectError(422, () -> o.hold("t", "A0"));
        expectError(422, () -> o.hold("t", "A1,A2,A3,A4,A5,A6,A7,A8,A9"));
        expectError(404, () -> o.hold("nope", "A1"));
        BoxOffice.Hold h = o.hold("t", "B1, b1 ,B2"); // duplicates and case collapse
        check(h.seats().size() == 2, "duplicates should collapse, got " + h.seats());
    }

    static void holdsExpire() {
        MutableClock clock = new MutableClock();
        BoxOffice o = office(clock);
        o.hold("t", "D4,D5");
        clock.advance(Duration.ofSeconds(299));
        check(o.expireAll() == 0, "nothing should expire before the deadline");
        clock.advance(Duration.ofSeconds(1));
        check(o.expireAll() == 1, "the hold should expire at the deadline");
        check(o.snapshot("t").seats().charAt(idx("D4")) == 'F', "D4 should be free again");
        check(o.activeHolds() == 0, "no holds should remain");
    }

    static void checkoutSells() {
        BoxOffice o = office();
        BoxOffice.Hold h = o.hold("t", "A1,E5,L16"); // premium, standard, balcony
        BoxOffice.Order order = o.checkout(h.id(), "  Salma   Bennani ");
        check(order.totalCents() == 45000 + 28000 + 15000, "wrong total " + order.totalCents());
        check(order.code().matches("SW-[A-Z2-9]{6}"), "bad code " + order.code());
        check(order.name().equals("Salma Bennani"), "name should be tidied: " + order.name());
        String seats = o.snapshot("t").seats();
        check(seats.charAt(idx("A1")) == 'S' && seats.charAt(idx("L16")) == 'S', "seats should be sold");
        expectError(404, () -> o.checkout(h.id(), "Salma Bennani")); // a hold books once
    }

    static void checkoutAfterExpiry() {
        MutableClock clock = new MutableClock();
        BoxOffice o = office(clock);
        BoxOffice.Hold h = o.hold("t", "F1");
        clock.advance(Duration.ofMinutes(6));
        expectError(410, () -> o.checkout(h.id(), "Late Buyer"));
        check(o.snapshot("t").seats().charAt(idx("F1")) == 'F', "F1 should be released");
    }

    static void releaseFrees() {
        BoxOffice o = office();
        BoxOffice.Hold h = o.hold("t", "G1,G2");
        o.release(h.id());
        check(o.snapshot("t").seats().startsWith("F"), "seats should be free");
        check(o.snapshot("t").seats().charAt(idx("G2")) == 'F', "G2 should be free");
        expectError(404, () -> o.release(h.id()));
    }

    static void nameValidation() {
        BoxOffice o = office();
        BoxOffice.Hold h = o.hold("t", "H1");
        expectError(422, () -> o.checkout(h.id(), "x"));
        expectError(422, () -> o.checkout(h.id(), "a".repeat(61)));
        expectError(422, () -> o.checkout(h.id(), "Bad\u0007Name"));
        check(o.checkout(h.id(), "Ok Name").seats().equals(List.of("H1")), "valid name should book");
    }

    static void raceForOneSeat() throws Exception {
        for (int round = 0; round < 20; round++) {
            BoxOffice o = office();
            int threads = 64;
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger wins = new AtomicInteger(), conflicts = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        o.hold("t", "C7,C8");
                        wins.incrementAndGet();
                    } catch (BoxOfficeException e) {
                        if (e.status == 409) conflicts.incrementAndGet();
                    } catch (InterruptedException ignored) {
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            check(pool.awaitTermination(10, TimeUnit.SECONDS), "race did not finish");
            check(wins.get() == 1, "round " + round + ": expected 1 winner, got " + wins.get());
            check(conflicts.get() == threads - 1, "everyone else should get a 409");
        }
    }

    static void statsAddUp() {
        BoxOffice o = office();
        o.seedSales("t", 0.4, 3);
        BoxOffice.Hold a = o.hold("t", firstFree(o, 3));
        o.checkout(a.id(), "First Buyer");
        o.hold("t", firstFree(o, 2));
        BoxOffice.Stats s = o.stats("t");
        check(s.sold() + s.held() + s.free() == s.capacity(), "sold+held+free != capacity");
        check(s.held() == 2, "held should be 2, got " + s.held());
        long tierRevenue = s.tiers().stream().mapToLong(t -> t.sold() * t.priceCents()).sum();
        check(tierRevenue == s.revenueCents(), "tier revenue " + tierRevenue + " != " + s.revenueCents());
        check(s.onlineOrders() == 1 && s.recent().size() == 1, "one online order expected");
    }

    static void masksNames() {
        check(ApiServer.maskName("Salma Bennani").equals("Salma B."), ApiServer.maskName("Salma Bennani"));
        check(ApiServer.maskName("Youssef El Amrani").equals("Youssef A."), ApiServer.maskName("Youssef El Amrani"));
        check(ApiServer.maskName("Cher").equals("Cher"), "single names stay");
    }

    // ------------------------------------------------------------------ http

    static void httpRoundTrip() throws Exception {
        withServer((base, http) -> {
            check(get(http, base + "/api/shows").statusCode() == 200, "shows should list");
            HttpResponse<String> show = get(http, base + "/api/shows/t");
            check(show.body().contains("\"perRow\":16"), "detail should carry the layout");

            HttpResponse<String> hold = post(http, base + "/api/shows/t/holds", "{\"seats\":\"B3,B4\"}");
            check(hold.statusCode() == 201, "hold should be 201, got " + hold.statusCode() + " " + hold.body());
            String holdId = hold.body().replaceAll(".*\"holdId\":\"([A-Z0-9]+)\".*", "$1");

            check(post(http, base + "/api/shows/t/holds", "{\"seats\":\"B4\"}").statusCode() == 409, "conflict");
            check(post(http, base + "/api/shows/t/holds", "not json").statusCode() == 400, "bad json");
            check(post(http, base + "/api/shows/t/holds", "{\"seats\":\"" + "A1,".repeat(2000) + "\"}").statusCode() == 413,
                    "oversized body");

            HttpResponse<String> order = post(http, base + "/api/holds/" + holdId + "/checkout", "{\"name\":\"Nadia Tazi\"}");
            check(order.statusCode() == 201 && order.body().contains("\"code\":\"SW-"), "checkout: " + order.body());

            HttpResponse<String> stats = get(http, base + "/api/shows/t/stats");
            check(stats.body().contains("\"name\":\"Nadia T.\""), "stats should mask the name: " + stats.body());
            check(!stats.body().contains("Tazi"), "the full name must not leak");
            check(get(http, base + "/api/nothing").statusCode() == 404, "unknown route");
        });
    }

    static void liveStream() throws Exception {
        withServer((base, http) -> {
            var conn = (java.net.HttpURLConnection) URI.create(base + "/api/shows/t/stream").toURL().openConnection();
            conn.setReadTimeout(5000);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String first = readEvent(in, "seats");
                check(first.contains("FFFF"), "first event should be the seat map");
                post(http, base + "/api/shows/t/holds", "{\"seats\":\"A1\"}");
                String next = readEvent(in, "seats");
                check(next.contains("\"seats\":\"H"), "pushed seats should show A1 held: " + next);
            } finally {
                conn.disconnect();
            }
        });
    }

    static void staticTraversal() throws Exception {
        withServer((base, http) -> {
            check(get(http, base + "/").statusCode() == 200, "index should serve");
            check(get(http, base + "/%2e%2e/build.sh").statusCode() == 404, "encoded traversal must 404");
            check(get(http, base + "/../build.sh").statusCode() == 404, "traversal must 404");
        });
    }

    // ------------------------------------------------------------------ helpers

    interface ServerTest { void run(String base, HttpClient http) throws Exception; }

    static void withServer(ServerTest t) throws Exception {
        Path web = Files.createTempDirectory("seatwise-web");
        Files.writeString(web.resolve("index.html"), "<!doctype html><title>t</title>");
        ApiServer server = new ApiServer(office(), "127.0.0.1", 0, web);
        server.start();
        try {
            t.run("http://127.0.0.1:" + server.port(), HttpClient.newHttpClient());
        } finally {
            server.stop();
        }
    }

    static String readEvent(BufferedReader in, String type) throws Exception {
        String line;
        boolean match = false;
        while ((line = in.readLine()) != null) {
            if (line.equals("event: " + type)) match = true;
            else if (match && line.startsWith("data: ")) return line.substring(6);
        }
        throw new AssertionError("stream ended before a " + type + " event");
    }

    static HttpResponse<String> get(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> post(HttpClient http, String url, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json").build(), HttpResponse.BodyHandlers.ofString());
    }

    static BoxOffice office() { return office(Clock.systemUTC()); }

    static BoxOffice office(Clock clock) {
        Show s = new Show("t", "Test", "", "Hall", "2027-01-01T20:00", 12, 16, 45000, 28000, 15000);
        return new BoxOffice(clock, Duration.ofSeconds(300), List.of(s));
    }

    static int idx(String label) {
        return (label.charAt(0) - 'A') * 16 + Integer.parseInt(label.substring(1)) - 1;
    }

    static String firstFree(BoxOffice o, int n) {
        String seats = o.snapshot("t").seats();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < seats.length() && out.size() < n; i++) {
            if (seats.charAt(i) == 'F') out.add((char) ('A' + i / 16) + Integer.toString(i % 16 + 1));
        }
        return String.join(",", out);
    }

    static void expectError(int status, Runnable r) {
        try {
            r.run();
        } catch (BoxOfficeException e) {
            check(e.status == status, "expected " + status + ", got " + e.status + " (" + e.getMessage() + ")");
            return;
        }
        throw new AssertionError("expected an error " + status);
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    interface Body { void run() throws Exception; }

    static void run(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  ok    " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("  FAIL  " + name + ": " + t.getMessage());
        }
    }

    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2027-01-10T12:00:00Z");
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
