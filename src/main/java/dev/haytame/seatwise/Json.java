package dev.haytame.seatwise;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal JSON support so the project has zero dependencies.
 * Writes maps, collections, strings, numbers, booleans and null.
 * Reads one flat object of string / number values (all the API accepts).
 */
final class Json {
    private Json() {}

    static String write(Object v) {
        StringBuilder sb = new StringBuilder();
        write(v, sb);
        return sb.toString();
    }

    private static void write(Object v, StringBuilder sb) {
        if (v == null) sb.append("null");
        else if (v instanceof String s) quote(s, sb);
        else if (v instanceof Number || v instanceof Boolean) sb.append(v);
        else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(String.valueOf(e.getKey()), sb);
                sb.append(':');
                write(e.getValue(), sb);
            }
            sb.append('}');
        } else if (v instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) sb.append(',');
                first = false;
                write(o, sb);
            }
            sb.append(']');
        } else quote(v.toString(), sb);
    }

    private static void quote(String s, StringBuilder sb) {
        sb.append('"');
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '<' -> sb.append("\\u003c"); // safe to embed in HTML
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        sb.append('"');
    }

    /** Parse {"key": "value" | number, ...}. Throws IllegalArgumentException on anything else. */
    static Map<String, String> readFlatObject(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        Cursor c = new Cursor(s.strip());
        c.expect('{');
        c.ws();
        if (c.peek() == '}') return out;
        while (true) {
            c.ws();
            String key = c.string();
            c.ws();
            c.expect(':');
            c.ws();
            out.put(key, c.peek() == '"' ? c.string() : c.number());
            c.ws();
            char ch = c.next();
            if (ch == '}') break;
            if (ch != ',') throw new IllegalArgumentException("Expected , or }");
        }
        return out;
    }

    private static final class Cursor {
        final String s;
        int i;
        Cursor(String s) { this.s = s; }
        char peek() { if (i >= s.length()) throw new IllegalArgumentException("Unexpected end"); return s.charAt(i); }
        char next() { char ch = peek(); i++; return ch; }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        void expect(char ch) { if (next() != ch) throw new IllegalArgumentException("Expected " + ch); }
        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                char ch = next();
                if (ch == '"') return sb.toString();
                if (ch == '\\') {
                    char e = next();
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case 'u' -> { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                        default -> sb.append(e);
                    }
                } else sb.append(ch);
            }
        }
        String number() {
            int start = i;
            while (i < s.length() && "+-.0123456789eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw new IllegalArgumentException("Expected a string or number");
            return s.substring(start, i);
        }
    }
}
