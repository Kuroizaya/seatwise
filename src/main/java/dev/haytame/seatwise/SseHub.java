package dev.haytame.seatwise;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server-Sent Events: every open seat map keeps one connection, and gets the new seat string
 * whenever a seat changes. Plain HTTP, so it works through proxies and needs no library.
 */
final class SseHub {

    static final int MAX_CLIENTS = 300;

    private static final class Client {
        final HttpExchange ex;
        final OutputStream out;
        final CountDownLatch closed = new CountDownLatch(1);
        Client(HttpExchange ex) {
            this.ex = ex;
            this.out = ex.getResponseBody();
        }
    }

    private final Map<String, List<Client>> byShow = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();

    int viewers(String showId) {
        List<Client> list = byShow.get(showId);
        return list == null ? 0 : list.size();
    }

    /** Reserves a slot for one more live viewer; call {@link #serve} only after it returns true. */
    boolean tryJoin() {
        if (total.incrementAndGet() > MAX_CLIENTS) {
            total.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Takes over the exchange and blocks (on a virtual thread) until the browser goes away. */
    void serve(HttpExchange ex, String showId, String firstPayload) throws IOException {
        Client c = new Client(ex);
        try {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
            ex.getResponseHeaders().set("X-Accel-Buffering", "no");
            ex.sendResponseHeaders(200, 0);
            byShow.computeIfAbsent(showId, k -> new CopyOnWriteArrayList<>()).add(c);
            if (!send(c, "retry: 3000\n\n") || !send(c, event("seats", firstPayload))) return;
            broadcastViewers(showId);
            c.closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            List<Client> list = byShow.get(showId);
            if (list != null) list.remove(c);
            total.decrementAndGet();
            ex.close();
            broadcastViewers(showId);
        }
    }

    void broadcast(String showId, String type, String json) {
        List<Client> list = byShow.get(showId);
        if (list == null) return;
        String msg = event(type, json);
        for (Client c : list) send(c, msg);
    }

    void broadcastViewers(String showId) {
        broadcast(showId, "viewers", "{\"viewers\":" + viewers(showId) + "}");
    }

    /** A comment line every few seconds keeps idle proxies from cutting the stream and finds dead clients. */
    void heartbeat() {
        for (List<Client> list : byShow.values()) for (Client c : list) send(c, ": ping\n\n");
    }

    void closeAll() {
        for (List<Client> list : byShow.values()) for (Client c : list) c.closed.countDown();
    }

    private static String event(String type, String json) {
        return "event: " + type + "\ndata: " + json + "\n\n";
    }

    private static boolean send(Client c, String msg) {
        synchronized (c) {
            try {
                c.out.write(msg.getBytes(StandardCharsets.UTF_8));
                c.out.flush();
                return true;
            } catch (IOException e) {
                c.closed.countDown();
                return false;
            }
        }
    }
}
