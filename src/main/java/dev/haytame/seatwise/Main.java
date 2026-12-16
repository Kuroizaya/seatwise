package dev.haytame.seatwise;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * Starts Seatwise.
 *   PORT         port to listen on (default 8090; hosts such as Render set it)
 *   HOST         interface to bind (default 127.0.0.1; use 0.0.0.0 in a container)
 *   HOLD_SECONDS how long a seat hold lasts (default 300)
 *   STATIC_DIR   folder with the web app (default out/static)
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(env("PORT", args.length > 0 ? args[0] : "8090"));
        String host = env("HOST", "127.0.0.1");
        Duration ttl = Duration.ofSeconds(Long.parseLong(env("HOLD_SECONDS", "300")));
        Path web = Path.of(env("STATIC_DIR", "out/static"));

        BoxOffice office = demoOffice(Clock.systemUTC(), ttl);
        ApiServer server = new ApiServer(office, host, port, web);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
        System.out.println("Seatwise running on http://" + host + ":" + server.port());
    }

    /** The demo line-up: invented shows in an invented hall, with some seats already sold at the box office. */
    static BoxOffice demoOffice(Clock clock, Duration ttl) {
        List<Show> lineup = List.of(
                new Show("gnawa-nights", "Gnawa Nights", "Guembri, qraqeb and a late set",
                        "Salle Riad, Tétouan", "2027-01-15T20:30", 12, 16, 45000, 28000, 15000),
                new Show("andalusi-strings", "Andalusi Strings", "Chamber orchestra, nuba repertoire",
                        "Salle Riad, Tétouan", "2027-01-22T19:00", 12, 16, 38000, 24000, 12000),
                new Show("comedy-cellar", "Comedy Cellar", "Stand-up night in Darija and French",
                        "Salle Riad, Tétouan", "2027-02-05T21:00", 12, 16, 25000, 18000, 9000));
        BoxOffice office = new BoxOffice(clock, ttl, lineup);
        office.seedSales("gnawa-nights", 0.42, 7);
        office.seedSales("andalusi-strings", 0.25, 11);
        office.seedSales("comedy-cellar", 0.6, 13);
        return office;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}
