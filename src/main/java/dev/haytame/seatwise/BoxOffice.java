package dev.haytame.seatwise;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The booking rules. Every change to a show's seats happens inside {@code synchronized (show)},
 * so a hold is all-or-nothing and two buyers can never get the same seat.
 */
public final class BoxOffice {

    public static final int MAX_SEATS_PER_HOLD = 8;
    static final int MAX_ACTIVE_HOLDS = 500;
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O, 1/I
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class BoxOfficeException extends RuntimeException {
        final int status;
        BoxOfficeException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public record Hold(String id, String showId, List<Integer> seats, Instant expiresAt) {}

    public record Order(String code, String showId, List<String> seats, String name,
                        long totalCents, Instant createdAt, boolean online) {}

    private final Clock clock;
    private final Duration holdTtl;
    private final Map<String, Show> shows = new LinkedHashMap<>(); // fixed after construction
    private final Map<String, Hold> holds = new ConcurrentHashMap<>();
    private final List<Order> orders = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();

    public BoxOffice(Clock clock, Duration holdTtl, Collection<Show> lineup) {
        this.clock = clock;
        this.holdTtl = holdTtl;
        for (Show s : lineup) shows.put(s.id, s);
    }

    /** Called with a show id after its seats change. */
    public void onChange(Consumer<String> listener) { listeners.add(listener); }

    public Collection<Show> shows() { return shows.values(); }

    public Show show(String id) {
        Show s = shows.get(id);
        if (s == null) throw new BoxOfficeException(404, "No show with id " + id + ".");
        return s;
    }

    // ------------------------------------------------------------------ holds

    public Hold hold(String showId, String seatList) {
        Show show = show(showId);
        List<Integer> wanted = parseSeats(show, seatList);
        if (holds.size() >= MAX_ACTIVE_HOLDS) {
            throw new BoxOfficeException(503, "The box office is busy. Try again in a minute.");
        }
        Instant now = clock.instant();
        Hold hold;
        synchronized (show) {
            expireLocked(show, now);
            List<String> taken = new ArrayList<>();
            for (int i : wanted) if (show.status[i] != Show.FREE) taken.add(show.labelOf(i));
            if (!taken.isEmpty()) {
                throw new BoxOfficeException(409, "Already taken: " + String.join(", ", taken) + ".");
            }
            hold = new Hold(token(16), showId, List.copyOf(wanted), now.plus(holdTtl));
            for (int i : wanted) {
                show.status[i] = Show.HELD;
                show.owner[i] = hold.id();
            }
            show.version++;
            holds.put(hold.id(), hold);
        }
        changed(showId);
        return hold;
    }

    public void release(String holdId) {
        Hold hold = holds.get(holdId);
        if (hold == null) throw new BoxOfficeException(404, "Hold not found. It may have expired.");
        Show show = show(hold.showId());
        synchronized (show) {
            if (holds.remove(holdId) == null) return;
            freeLocked(show, hold);
        }
        changed(show.id);
    }

    public Order checkout(String holdId, String rawName) {
        String name = rawName == null ? "" : rawName.strip().replaceAll("\\s+", " ");
        if (name.length() < 2 || name.length() > 60 || name.chars().anyMatch(Character::isISOControl)) {
            throw new BoxOfficeException(422, "Enter the name for the tickets (2 to 60 characters).");
        }
        Hold hold = holds.get(holdId);
        if (hold == null) throw new BoxOfficeException(404, "Hold not found. It may have expired or already been booked.");
        Show show = show(hold.showId());
        Instant now = clock.instant();
        Order order;
        boolean expired = false;
        synchronized (show) {
            if (holds.remove(holdId) == null) {
                throw new BoxOfficeException(404, "Hold not found. It may have expired or already been booked.");
            }
            if (!now.isBefore(hold.expiresAt())) {
                freeLocked(show, hold);
                expired = true;
                order = null;
            } else {
                String code = "SW-" + token(6);
                long total = 0;
                for (int i : hold.seats()) {
                    show.status[i] = Show.SOLD;
                    show.owner[i] = code;
                    total += show.priceOf(i);
                }
                show.version++;
                order = new Order(code, show.id, show.labels(hold.seats()), name, total, now, true);
                orders.add(order);
            }
        }
        changed(show.id);
        if (expired) throw new BoxOfficeException(410, "Your hold expired, so the seats were released. Pick them again.");
        return order;
    }

    /** Releases every hold past its expiry. Run on a timer; also done lazily before each new hold. */
    public int expireAll() {
        Instant now = clock.instant();
        int released = 0;
        for (Show show : shows.values()) {
            int n;
            synchronized (show) {
                n = expireLocked(show, now);
            }
            if (n > 0) changed(show.id);
            released += n;
        }
        return released;
    }

    private int expireLocked(Show show, Instant now) {
        int n = 0;
        for (Hold h : holds.values()) {
            if (h.showId().equals(show.id) && !now.isBefore(h.expiresAt()) && holds.remove(h.id()) != null) {
                freeLocked(show, h);
                n++;
            }
        }
        return n;
    }

    private static void freeLocked(Show show, Hold hold) {
        for (int i : hold.seats()) {
            if (hold.id().equals(show.owner[i])) {
                show.status[i] = Show.FREE;
                show.owner[i] = null;
            }
        }
        show.version++;
    }

    // ------------------------------------------------------------------ reading

    public record Snapshot(String seats, long version) {}

    public Snapshot snapshot(String showId) {
        Show show = show(showId);
        synchronized (show) {
            return new Snapshot(show.seatString(), show.version);
        }
    }

    public record TierStat(Show.Tier tier, long priceCents, int capacity, int sold) {}

    public record Stats(int capacity, int sold, int held, int free, long revenueCents,
                        int onlineOrders, List<TierStat> tiers, List<Order> recent) {}

    public Stats stats(String showId) {
        Show show = show(showId);
        int sold = 0, held = 0;
        long revenue = 0;
        int[] tierCap = new int[Show.Tier.values().length];
        int[] tierSold = new int[tierCap.length];
        synchronized (show) {
            for (int i = 0; i < show.capacity(); i++) {
                int t = show.tierOf(i).ordinal();
                tierCap[t]++;
                if (show.status[i] == Show.SOLD) {
                    sold++;
                    tierSold[t]++;
                    revenue += show.priceOf(i);
                } else if (show.status[i] == Show.HELD) {
                    held++;
                }
            }
        }
        List<TierStat> tiers = new ArrayList<>();
        for (Show.Tier t : Show.Tier.values()) {
            tiers.add(new TierStat(t, show.priceCents[t.ordinal()], tierCap[t.ordinal()], tierSold[t.ordinal()]));
        }
        List<Order> online = orders.stream().filter(o -> o.online() && o.showId().equals(showId)).toList();
        List<Order> recent = new ArrayList<>(online.subList(Math.max(0, online.size() - 8), online.size()));
        java.util.Collections.reverse(recent);
        return new Stats(show.capacity(), sold, held, show.capacity() - sold - held, revenue, online.size(), tiers, recent);
    }

    public int activeHolds() { return holds.size(); }

    // ------------------------------------------------------------------ seeding

    /** Marks a share of seats as box-office sales so a fresh demo does not look empty. Deterministic per show. */
    public void seedSales(String showId, double share, long seed) {
        Show show = show(showId);
        Random rnd = new Random(seed);
        synchronized (show) {
            for (int i = 0; i < show.capacity(); i++) {
                // Front rows sell faster, like a real hall.
                double p = share * (show.tierOf(i) == Show.Tier.PREMIUM ? 1.5 : show.tierOf(i) == Show.Tier.BALCONY ? 0.6 : 1.0);
                if (show.status[i] == Show.FREE && rnd.nextDouble() < p) {
                    String code = "BOX-" + i;
                    show.status[i] = Show.SOLD;
                    show.owner[i] = code;
                    orders.add(new Order(code, showId, List.of(show.labelOf(i)), "Box office", show.priceOf(i),
                            clock.instant(), false));
                }
            }
            show.version++;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static List<Integer> parseSeats(Show show, String seatList) {
        if (seatList == null || seatList.isBlank()) throw new BoxOfficeException(422, "Pick at least one seat.");
        Set<Integer> out = new LinkedHashSet<>();
        for (String raw : seatList.split(",")) {
            String label = raw.strip();
            if (label.isEmpty()) continue;
            int idx = show.indexOf(label);
            if (idx < 0) throw new BoxOfficeException(422, "There is no seat " + label + " in this hall.");
            out.add(idx);
        }
        if (out.isEmpty()) throw new BoxOfficeException(422, "Pick at least one seat.");
        if (out.size() > MAX_SEATS_PER_HOLD) {
            throw new BoxOfficeException(422, "You can hold up to " + MAX_SEATS_PER_HOLD + " seats at a time.");
        }
        return List.copyOf(out);
    }

    private static String token(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        return sb.toString();
    }

    private void changed(String showId) {
        for (Consumer<String> l : listeners) {
            try {
                l.accept(showId);
            } catch (RuntimeException e) {
                System.err.println("Listener failed: " + e);
            }
        }
    }
}
