package com.mybrain.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A small JSON reader and writer (objects become LinkedHashMap, arrays ArrayList, numbers Double or Long). */
public final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    public static Object parse(String text) {
        Json j = new Json(text);
        j.ws();
        Object v = j.value(0);
        j.ws();
        if (j.i != j.s.length()) throw j.err();
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object o = parse(text);
        if (!(o instanceof Map)) throw new IllegalArgumentException("JSON object expected");
        return (Map<String, Object>) o;
    }

    private IllegalArgumentException err() { return new IllegalArgumentException("bad JSON near character " + i); }

    private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

    private Object value(int depth) {
        if (depth > 200 || i >= s.length()) throw err();
        char c = s.charAt(i);
        switch (c) {
            case '{': {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (peek('}')) { i++; return m; }
                while (true) {
                    ws();
                    if (!peek('"')) throw err();
                    String k = string();
                    ws(); expect(':'); ws();
                    m.put(k, value(depth + 1));
                    ws();
                    if (peek(',')) { i++; continue; }
                    expect('}');
                    return m;
                }
            }
            case '[': {
                i++;
                List<Object> a = new ArrayList<>();
                ws();
                if (peek(']')) { i++; return a; }
                while (true) {
                    ws();
                    a.add(value(depth + 1));
                    ws();
                    if (peek(',')) { i++; continue; }
                    expect(']');
                    return a;
                }
            }
            case '"': return string();
            case 't': word("true"); return Boolean.TRUE;
            case 'f': word("false"); return Boolean.FALSE;
            case 'n': word("null"); return null;
            default: return number();
        }
    }

    private boolean peek(char c) { return i < s.length() && s.charAt(i) == c; }
    private void expect(char c) { if (!peek(c)) throw err(); i++; }
    private void word(String w) { if (!s.startsWith(w, i)) throw err(); i += w.length(); }

    private Object number() {
        int st = i;
        boolean frac = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+') i++;
            else if (c == '.' || c == 'e' || c == 'E') { frac = true; i++; }
            else break;
        }
        String t = s.substring(st, i);
        if (t.isEmpty()) throw err();
        try {
            if (!frac) return Long.parseLong(t);
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            try { return Double.parseDouble(t); } catch (NumberFormatException e2) { throw err(); }
        }
    }

    private String string() {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (true) {
            if (i >= s.length()) throw err();
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            if (i >= s.length()) throw err();
            char e = s.charAt(i++);
            switch (e) {
                case '"': b.append('"'); break;
                case '\\': b.append('\\'); break;
                case '/': b.append('/'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'u':
                    if (i + 4 > s.length()) throw err();
                    b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                    break;
                default: throw err();
            }
        }
    }

    // ------------------------------------------------------------------ writing

    public static String write(Object v) { StringBuilder b = new StringBuilder(); write(b, v, -1, 0); return b.toString(); }

    public static String pretty(Object v) { StringBuilder b = new StringBuilder(); write(b, v, 2, 0); return b.toString(); }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder b, Object v, int indent, int level) {
        if (v == null) b.append("null");
        else if (v instanceof String) quote(b, (String) v);
        else if (v instanceof Boolean) b.append(v.toString());
        else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) b.append("null");
            else if (d == Math.rint(d) && Math.abs(d) < 1e15) b.append((long) d).append(".0");
            else b.append(d);
        } else if (v instanceof Number) b.append(((Number) v).longValue());
        else if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                nl(b, indent, level + 1);
                quote(b, e.getKey());
                b.append(indent >= 0 ? ": " : ":");
                write(b, e.getValue(), indent, level + 1);
            }
            if (!m.isEmpty()) nl(b, indent, level);
            b.append('}');
        } else if (v instanceof List) {
            List<Object> a = (List<Object>) v;
            b.append('[');
            for (int k = 0; k < a.size(); k++) {
                if (k > 0) b.append(',');
                nl(b, indent, level + 1);
                write(b, a.get(k), indent, level + 1);
            }
            if (!a.isEmpty()) nl(b, indent, level);
            b.append(']');
        } else if (v instanceof int[]) {
            List<Object> a = new ArrayList<>();
            for (int x : (int[]) v) a.add((long) x);
            write(b, a, indent, level);
        } else quote(b, v.toString());
    }

    private static void nl(StringBuilder b, int indent, int level) {
        if (indent < 0) return;
        b.append('\n');
        for (int k = 0; k < indent * level; k++) b.append(' ');
    }

    public static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
    }

    // ------------------------------------------------------------------ helpers

    public static int toInt(Object o) {
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d != Math.rint(d) || Math.abs(d) > Integer.MAX_VALUE) throw new IllegalArgumentException("integer expected");
            return (int) d;
        }
        throw new IllegalArgumentException("number expected");
    }

    public static long toLong(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        throw new IllegalArgumentException("number expected");
    }

    public static double toDouble(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        throw new IllegalArgumentException("number expected");
    }

    public static String str(Map<String, Object> m, String key, String def) {
        Object o = m.get(key);
        return o instanceof String ? (String) o : def;
    }

    public static double num(Map<String, Object> m, String key, double def) {
        Object o = m.get(key);
        return o instanceof Number ? ((Number) o).doubleValue() : def;
    }
}
