package org.streamcollab.server.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small strict JSON reader/writer for the server's control channel and wire mapping.
 *
 * <p>Used because no JSON dependency has been pinned yet (decisions.md open item). Values map to
 * {@code Map<String,Object>} (insertion ordered), {@code List<Object>}, {@code String},
 * {@code Long} (integers), {@code Double} (fractions/exponents), {@code Boolean} and
 * {@code null}. The parser is strict and bounded: it rejects duplicate keys, trailing data,
 * unescaped control characters, leading zeros, integers outside the {@code long} range and
 * nesting deeper than {@link #MAX_DEPTH}. Input size is bounded by the caller's framing.
 */
public final class Json {
    public static final int MAX_DEPTH = 16;

    private Json() {
    }

    /** Thrown for malformed input. Messages contain positions only, never input text. */
    public static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        ParseException(String message, int pos) {
            super(message + " at offset " + pos);
        }
    }

    // ----------------------------------------------------------------------- parsing

    public static Object parse(String text) throws ParseException {
        Parser p = new Parser(text);
        p.skipWs();
        Object v = p.value(0);
        p.skipWs();
        if (p.pos != text.length()) {
            throw new ParseException("trailing data", p.pos);
        }
        return v;
    }

    /** Parses and requires a top-level object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) throws ParseException {
        Object v = parse(text);
        if (!(v instanceof Map)) {
            throw new ParseException("expected object", 0);
        }
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object value(int depth) throws ParseException {
            if (depth > MAX_DEPTH) {
                throw new ParseException("nesting too deep", pos);
            }
            if (pos >= s.length()) {
                throw new ParseException("unexpected end", pos);
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield number();
                    }
                    throw new ParseException("unexpected character", pos);
                }
            };
        }

        private Object literal(String word, Object v) throws ParseException {
            if (!s.startsWith(word, pos)) {
                throw new ParseException("invalid literal", pos);
            }
            pos += word.length();
            return v;
        }

        private Map<String, Object> object(int depth) throws ParseException {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++;
            skipWs();
            if (peek() == '}') {
                pos++;
                return m;
            }
            while (true) {
                skipWs();
                if (peek() != '"') {
                    throw new ParseException("expected key", pos);
                }
                String key = string();
                skipWs();
                expect(':');
                skipWs();
                Object v = value(depth + 1);
                if (m.containsKey(key)) {
                    throw new ParseException("duplicate key", pos);
                }
                m.put(key, v);
                skipWs();
                char c = next();
                if (c == '}') {
                    return m;
                }
                if (c != ',') {
                    throw new ParseException("expected , or }", pos - 1);
                }
            }
        }

        private List<Object> array(int depth) throws ParseException {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWs();
                list.add(value(depth + 1));
                skipWs();
                char c = next();
                if (c == ']') {
                    return list;
                }
                if (c != ',') {
                    throw new ParseException("expected , or ]", pos - 1);
                }
            }
        }

        private String string() throws ParseException {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= s.length()) {
                    throw new ParseException("unterminated string", pos);
                }
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new ParseException("control character in string", pos - 1);
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                char e = next();
                switch (e) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > s.length()) {
                            throw new ParseException("bad unicode escape", pos);
                        }
                        try {
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException ex) {
                            throw new ParseException("bad unicode escape", pos);
                        }
                        pos += 4;
                    }
                    default -> throw new ParseException("bad escape", pos - 1);
                }
            }
        }

        private Object number() throws ParseException {
            int start = pos;
            if (peek() == '-') {
                pos++;
            }
            if (peek() == '0') {
                pos++;
                if (Character.isDigit(peek())) {
                    throw new ParseException("leading zero", pos);
                }
            } else if (Character.isDigit(peek())) {
                while (Character.isDigit(peek())) {
                    pos++;
                }
            } else {
                throw new ParseException("bad number", pos);
            }
            boolean fraction = false;
            if (peek() == '.') {
                fraction = true;
                pos++;
                if (!Character.isDigit(peek())) {
                    throw new ParseException("bad fraction", pos);
                }
                while (Character.isDigit(peek())) {
                    pos++;
                }
            }
            if (peek() == 'e' || peek() == 'E') {
                fraction = true;
                pos++;
                if (peek() == '+' || peek() == '-') {
                    pos++;
                }
                if (!Character.isDigit(peek())) {
                    throw new ParseException("bad exponent", pos);
                }
                while (Character.isDigit(peek())) {
                    pos++;
                }
            }
            String num = s.substring(start, pos);
            try {
                return fraction ? (Object) Double.parseDouble(num) : (Object) Long.parseLong(num);
            } catch (NumberFormatException e) {
                throw new ParseException("number out of range", start);
            }
        }

        private char peek() {
            return pos < s.length() ? s.charAt(pos) : '\0';
        }

        private char next() throws ParseException {
            if (pos >= s.length()) {
                throw new ParseException("unexpected end", pos);
            }
            return s.charAt(pos++);
        }

        private void expect(char c) throws ParseException {
            if (next() != c) {
                throw new ParseException("expected '" + c + "'", pos - 1);
            }
        }
    }

    // ----------------------------------------------------------------------- writing

    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String str) {
            quote(sb, str);
        } else if (v instanceof Boolean || v instanceof Integer || v instanceof Long) {
            sb.append(v);
        } else if (v instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) {
                throw new IllegalArgumentException("non-finite number");
            }
            sb.append(d);
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                write(sb, list.get(i));
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("unsupported JSON type " + v.getClass().getName());
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c == ' ' || c == ' ') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ----------------------------------------------------------------------- typed access

    /** Builder for ordered objects: {@code Json.obj("a", 1, "b", "x")}. */
    public static Map<String, Object> obj(Object... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("odd key/value count");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /**
     * Strict typed view over a parsed object. Every accessor throws
     * {@link IllegalArgumentException} with the field name on type/presence errors.
     */
    public static final class Obj {
        private final Map<String, Object> map;

        public Obj(Map<String, Object> map) {
            this.map = map == null ? Collections.emptyMap() : map;
        }

        public Map<String, Object> raw() {
            return map;
        }

        /** Rejects unknown fields (strict schema per message type). */
        public Obj only(String... allowed) {
            outer:
            for (String k : map.keySet()) {
                for (String a : allowed) {
                    if (a.equals(k)) {
                        continue outer;
                    }
                }
                throw new IllegalArgumentException("unknown field: " + k);
            }
            return this;
        }

        public boolean has(String k) {
            return map.containsKey(k) && map.get(k) != null;
        }

        public String str(String k) {
            Object v = map.get(k);
            if (!(v instanceof String s)) {
                throw new IllegalArgumentException("field " + k + " must be a string");
            }
            return s;
        }

        public String optStr(String k) {
            return has(k) ? str(k) : null;
        }

        public long lng(String k) {
            Object v = map.get(k);
            if (!(v instanceof Long l)) {
                throw new IllegalArgumentException("field " + k + " must be an integer");
            }
            return l;
        }

        public int integer(String k) {
            long l = lng(k);
            if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("field " + k + " out of range");
            }
            return (int) l;
        }

        public boolean bool(String k) {
            Object v = map.get(k);
            if (!(v instanceof Boolean b)) {
                throw new IllegalArgumentException("field " + k + " must be a boolean");
            }
            return b;
        }

        @SuppressWarnings("unchecked")
        public Obj obj(String k) {
            Object v = map.get(k);
            if (!(v instanceof Map)) {
                throw new IllegalArgumentException("field " + k + " must be an object");
            }
            return new Obj((Map<String, Object>) v);
        }

        public Obj optObj(String k) {
            return has(k) ? obj(k) : new Obj(null);
        }
    }
}
