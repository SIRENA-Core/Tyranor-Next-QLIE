// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Parses and normalizes engine options supplied by Tyranor Next via {@code SETTINGS_JSON}.
 * Pure Java with no Android dependencies so desktop JVM tests verify the contract directly.
 */
public final class QlieSettings {
    public static final int MAX_SETTINGS_BYTES = 32 * 1024;
    public static final int MAX_PATH_LENGTH = 4096;
    private static final int MAX_NESTING_DEPTH = 32;

    public final boolean externalSaveRedirect;
    public final boolean unlockGalleryLogs;
    public final String pcSystemDataFile;
    public final boolean audio;
    public final boolean floatingControls;
    public final String fontFile;

    public QlieSettings(
        boolean externalSaveRedirect,
        boolean unlockGalleryLogs,
        String pcSystemDataFile,
        boolean audio,
        boolean floatingControls,
        String fontFile
    ) {
        this.externalSaveRedirect = externalSaveRedirect;
        this.unlockGalleryLogs = unlockGalleryLogs;
        this.pcSystemDataFile = normalizePath(pcSystemDataFile);
        this.audio = audio;
        this.floatingControls = floatingControls;
        this.fontFile = normalizePath(fontFile);
    }

    public static QlieSettings defaults() {
        return new QlieSettings(true, false, "", true, true, "");
    }

    public String effectivePcSystemDataFile() {
        return unlockGalleryLogs ? pcSystemDataFile : "";
    }

    public static QlieSettings parse(String rawJson, Consumer<String> warn) {
        if (rawJson == null || isRfcWhitespaceOnly(rawJson)) {
            return defaults();
        }
        if (rawJson.getBytes(StandardCharsets.UTF_8).length > MAX_SETTINGS_BYTES) {
            warn(warn, "SETTINGS_JSON exceeds 32 KiB; falling back to defaults");
            return defaults();
        }
        Map<String, Object> fields = parseFlatObject(rawJson, warn);
        if (fields == null) {
            return defaults();
        }
        boolean externalSaveRedirect = readBoolean(fields, "externalSaveRedirect", true, warn);
        boolean unlockGalleryLogs = readBoolean(fields, "unlockGalleryLogs", false, warn);
        String pcSystemDataFile = readPath(fields, "pcSystemDataFile", warn);
        boolean audio = readBoolean(fields, "audio", true, warn);
        boolean floatingControls = readBoolean(fields, "floatingControls", true, warn);
        String fontFile = readPath(fields, "fontFile", warn);
        return new QlieSettings(
            externalSaveRedirect,
            unlockGalleryLogs,
            pcSystemDataFile,
            audio,
            floatingControls,
            fontFile
        );
    }

    public String canonicalJson() {
        return "{"
            + "\"externalSaveRedirect\":" + externalSaveRedirect
            + ",\"unlockGalleryLogs\":" + unlockGalleryLogs
            + ",\"pcSystemDataFile\":" + jsonString(effectivePcSystemDataFile())
            + ",\"audio\":" + audio
            + ",\"floatingControls\":" + floatingControls
            + ",\"fontFile\":" + jsonString(fontFile)
            + "}";
    }

    public static String normalizePath(String raw) {
        if (raw == null) return "";
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\0' || Character.isISOControl(c)) return "";
        }
        String trimmed = trimSpaces(raw);
        if (trimmed.isEmpty() || trimmed.length() > MAX_PATH_LENGTH) return "";
        String[] parts = trimmed.split("[/\\\\]");
        for (String part : parts) {
            if ("..".equals(part) || ".".equals(part)) return "";
        }
        return trimmed;
    }

    private static boolean isRfcWhitespaceOnly(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') return false;
        }
        return true;
    }

    private static String trimSpaces(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == ' ') start++;
        while (end > start && value.charAt(end - 1) == ' ') end--;
        return value.substring(start, end);
    }

    private static boolean readBoolean(
        Map<String, Object> fields,
        String key,
        boolean fallback,
        Consumer<String> warn
    ) {
        if (!fields.containsKey(key)) return fallback;
        Object value = fields.get(key);
        if (value == null) return fallback;
        if (value instanceof Boolean) return (Boolean) value;
        warn(warn, "Ignoring non-boolean setting: " + key);
        return fallback;
    }

    private static String readPath(
        Map<String, Object> fields,
        String key,
        Consumer<String> warn
    ) {
        if (!fields.containsKey(key)) return "";
        Object value = fields.get(key);
        if (value == null) return "";
        if (!(value instanceof String)) {
            warn(warn, "Ignoring non-string setting: " + key);
            return "";
        }
        String raw = (String) value;
        if (trimSpaces(raw).isEmpty() && !containsControl(raw)) return "";
        String normalized = normalizePath(raw);
        if (normalized.isEmpty()) {
            warn(warn, "Ignoring invalid " + key + " path");
        }
        return normalized;
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0' || Character.isISOControl(c)) return true;
        }
        return false;
    }

    private static void warn(Consumer<String> warn, String message) {
        if (warn != null) warn.accept(message);
    }

    private static Map<String, Object> parseFlatObject(String src, Consumer<String> warn) {
        JsonReader r = new JsonReader(src);
        try {
            r.skipWs();
            if (!r.consume('{')) {
                warn(warn, "SETTINGS_JSON is not a JSON object; using defaults");
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            r.skipWs();
            if (r.consume('}')) {
                r.skipWs();
                if (!r.eof()) {
                    warn(warn, "SETTINGS_JSON has trailing content; using defaults");
                    return null;
                }
                return out;
            }
            while (true) {
                r.skipWs();
                String key = r.readString();
                r.skipWs();
                if (!r.consume(':')) throw new IllegalArgumentException("expected ':'");
                r.skipWs();
                Object val = r.readValue(0);
                out.put(key, val);
                r.skipWs();
                if (r.consume(',')) continue;
                if (r.consume('}')) break;
                throw new IllegalArgumentException("expected ',' or '}'");
            }
            r.skipWs();
            if (!r.eof()) throw new IllegalArgumentException("trailing characters");
            return out;
        } catch (IllegalArgumentException ex) {
            warn(warn, "Malformed SETTINGS_JSON (" + ex.getMessage() + "); using defaults");
            return null;
        }
    }

    private static final class JsonReader {
        private final String s;
        private int pos;

        JsonReader(String s) {
            this.s = s;
        }

        boolean eof() {
            return pos >= s.length();
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        boolean consume(char expected) {
            if (pos < s.length() && s.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        String readString() {
            if (!consume('"')) throw new IllegalArgumentException("expected string");
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException("unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("short unicode escape");
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = hexDigit(s.charAt(pos + i));
                                if (d < 0) throw new IllegalArgumentException("bad unicode escape");
                                code = (code << 4) | d;
                            }
                            sb.append((char) code);
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("unescaped control char");
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        Object readValue(int depth) {
            if (depth > MAX_NESTING_DEPTH) throw new IllegalArgumentException("nesting limit");
            if (eof()) throw new IllegalArgumentException("unexpected end");
            char c = s.charAt(pos);
            if (c == '"') return readString();
            if (c == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            if (c == '{') {
                skipObject(depth + 1);
                return new Object();
            }
            if (c == '[') {
                skipArray(depth + 1);
                return new Object();
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                int start = pos;
                if (s.charAt(pos) == '-') pos++;
                if (eof()) throw new IllegalArgumentException("bad number");
                char firstDigit = s.charAt(pos);
                if (firstDigit == '0') {
                    pos++;
                    if (!eof() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                        throw new IllegalArgumentException("leading zero");
                    }
                } else if (firstDigit >= '1' && firstDigit <= '9') {
                    pos++;
                    while (!eof() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                } else {
                    throw new IllegalArgumentException("bad number");
                }
                if (!eof() && s.charAt(pos) == '.') {
                    pos++;
                    if (eof() || s.charAt(pos) < '0' || s.charAt(pos) > '9') {
                        throw new IllegalArgumentException("bad fraction");
                    }
                    while (!eof() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                }
                if (!eof() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                    pos++;
                    if (!eof() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                    if (eof() || s.charAt(pos) < '0' || s.charAt(pos) > '9') {
                        throw new IllegalArgumentException("bad exponent");
                    }
                    while (!eof() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                }
                return Double.valueOf(s.substring(start, pos));
            }
            throw new IllegalArgumentException("unexpected token");
        }

        private void skipObject(int depth) {
            if (depth > MAX_NESTING_DEPTH) throw new IllegalArgumentException("nesting limit");
            pos++; // '{'
            skipWs();
            if (consume('}')) return;
            while (true) {
                skipWs();
                readString();
                skipWs();
                if (!consume(':')) throw new IllegalArgumentException("expected ':'");
                skipWs();
                readValue(depth);
                skipWs();
                if (consume(',')) continue;
                if (consume('}')) return;
                throw new IllegalArgumentException("expected ',' or '}'");
            }
        }

        private void skipArray(int depth) {
            if (depth > MAX_NESTING_DEPTH) throw new IllegalArgumentException("nesting limit");
            pos++; // '['
            skipWs();
            if (consume(']')) return;
            while (true) {
                skipWs();
                readValue(depth);
                skipWs();
                if (consume(',')) continue;
                if (consume(']')) return;
                throw new IllegalArgumentException("expected ',' or ']'");
            }
        }

        private static int hexDigit(char c) {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
        }
    }

    static String jsonString(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
