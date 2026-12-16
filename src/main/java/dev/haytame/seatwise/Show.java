package dev.haytame.seatwise;

import java.util.ArrayList;
import java.util.List;

/**
 * One performance in the hall: its seat layout, price tiers and the live state of every seat.
 * The seat arrays are only touched while holding this object's monitor (see BoxOffice).
 */
public final class Show {

    public enum Tier { PREMIUM, STANDARD, BALCONY }

    static final char FREE = 'F', HELD = 'H', SOLD = 'S';

    final String id;
    final String title;
    final String subtitle;
    final String venue;
    final String startsAt;
    final int rows;
    final int perRow;
    final long[] priceCents = new long[Tier.values().length];

    // Guarded by `this`.
    final char[] status;
    final String[] owner; // hold id while HELD, order code while SOLD
    long version;

    Show(String id, String title, String subtitle, String venue, String startsAt,
         int rows, int perRow, long premium, long standard, long balcony) {
        if (rows < 1 || rows > 26 || perRow < 1 || perRow > 40) throw new IllegalArgumentException("Bad layout");
        this.id = id;
        this.title = title;
        this.subtitle = subtitle;
        this.venue = venue;
        this.startsAt = startsAt;
        this.rows = rows;
        this.perRow = perRow;
        priceCents[Tier.PREMIUM.ordinal()] = premium;
        priceCents[Tier.STANDARD.ordinal()] = standard;
        priceCents[Tier.BALCONY.ordinal()] = balcony;
        status = new char[rows * perRow];
        owner = new String[rows * perRow];
        java.util.Arrays.fill(status, FREE);
    }

    int capacity() { return rows * perRow; }

    /** Front three rows are premium, the back third is balcony, the rest standard. */
    Tier tierOfRow(int row) {
        if (row < 3) return Tier.PREMIUM;
        if (row >= rows - Math.max(1, rows / 3)) return Tier.BALCONY;
        return Tier.STANDARD;
    }

    Tier tierOf(int index) { return tierOfRow(index / perRow); }

    long priceOf(int index) { return priceCents[tierOf(index).ordinal()]; }

    /** "C7" -> index, or -1 when the label is not a seat in this hall. */
    int indexOf(String label) {
        if (label == null || label.length() < 2 || label.length() > 3) return -1;
        int row = Character.toUpperCase(label.charAt(0)) - 'A';
        if (row < 0 || row >= rows) return -1;
        int n;
        try {
            n = Integer.parseInt(label.substring(1));
        } catch (NumberFormatException e) {
            return -1;
        }
        if (n < 1 || n > perRow) return -1;
        return row * perRow + (n - 1);
    }

    String labelOf(int index) {
        return (char) ('A' + index / perRow) + Integer.toString(index % perRow + 1);
    }

    List<String> labels(List<Integer> indexes) {
        List<String> out = new ArrayList<>(indexes.size());
        for (int i : indexes) out.add(labelOf(i));
        return out;
    }

    /** Seat states as one compact string, row by row: F free, H held, S sold. Caller holds the lock. */
    String seatString() { return new String(status); }
}
