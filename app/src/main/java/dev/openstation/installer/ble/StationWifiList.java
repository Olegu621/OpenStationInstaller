package dev.openstation.installer.ble;

import java.nio.charset.StandardCharsets;

/**
 * Reader for the station's {@code wifiList} characteristic value.
 *
 * <p>The 0921 firmware serializes its scan with Gson as
 * {@code [{"ssid":…,"signal":…,"secure":…}, …]} (see {@code uo1/d} in
 * {@code docs/PIPELINE_RECON.md}), deduplicated by SSID. Keeping the check here — instead
 * of inside the BLE client — keeps it pure Java, so {@link BleSelfTest} can exercise it in
 * a plain JVM.</p>
 *
 * <p>The JSON is read structurally (keys and decoded string values, not a raw substring
 * search): Gson escapes quotes, backslashes and HTML characters inside SSIDs, and an SSID
 * named like a key ({@code "ssid"}) must not match the key itself.</p>
 */
public final class StationWifiList {

    private StationWifiList() {
    }

    /** A decoded JSON string plus the index just past its closing quote. */
    private static final class ParsedString {
        final String value;
        final int end;

        ParsedString(String value, int end) {
            this.value = value;
            this.end = end;
        }
    }

    /** True when the station's JSON contains an entry for {@code ssid}. */
    public static boolean mentions(byte[] value, String ssid) {
        if (value == null || value.length == 0 || ssid == null || ssid.isEmpty()) {
            return false;
        }
        String text = new String(value, StandardCharsets.UTF_8);
        return findEntry(text, ssid) != null;
    }

    /**
     * The {@code secure} flag the station published for {@code ssid}, or null when the
     * entry is absent or the flag cannot be read. A visible entry with
     * {@code secure:false} means the station's radio sees an OPEN network: the SoftAP was
     * not started with WPA2-PSK, and a WPA credential can never associate with it.
     */
    public static Boolean secure(byte[] value, String ssid) {
        if (value == null || value.length == 0 || ssid == null || ssid.isEmpty()) {
            return null;
        }
        String text = new String(value, StandardCharsets.UTF_8);
        int[] entry = findEntry(text, ssid);
        if (entry == null) {
            return null;
        }
        String object = text.substring(entry[0], entry[1]);
        int from = 0;
        while (true) {
            int key = object.indexOf("\"secure\"", from);
            if (key < 0) {
                return null;
            }
            from = key + 8;
            int i = skipWhitespace(object, from);
            if (i >= object.length() || object.charAt(i) != ':') {
                continue;
            }
            i = skipWhitespace(object, i + 1);
            if (object.startsWith("true", i) && isValueEnd(object, i + 4)) {
                return Boolean.TRUE;
            }
            if (object.startsWith("false", i) && isValueEnd(object, i + 5)) {
                return Boolean.FALSE;
            }
        }
    }

    /**
     * Whether the AUTO credentials choice should take the hash path (UNKNOWN + SSID
     * hash): only when the station lists the AP and does not classify it as open. A
     * {@code secure:false} entry would make the station build an OPEN network from its
     * scan, which cannot join our WPA2-PSK SoftAP, so the typed WPA record is preferred.
     */
    public static boolean preferHashPath(boolean visible, Boolean secure) {
        return visible && !Boolean.FALSE.equals(secure);
    }

    /**
     * Returns {start, endExclusive} of the enclosing JSON object whose {@code ssid} value
     * decodes to {@code ssid}, or null when there is no complete such object. An
     * incomplete tail (a split BLE read) therefore never matches as a partial entry.
     */
    private static int[] findEntry(String text, String target) {
        int from = 0;
        while (true) {
            int key = text.indexOf("\"ssid\"", from);
            if (key < 0) {
                return null;
            }
            from = key + 6;
            int i = skipWhitespace(text, from);
            if (i >= text.length() || text.charAt(i) != ':') {
                continue;
            }
            i = skipWhitespace(text, i + 1);
            if (i >= text.length() || text.charAt(i) != '"') {
                continue;
            }
            ParsedString parsed = decodeString(text, i);
            if (parsed == null) {
                return null;
            }
            if (!target.equals(parsed.value)) {
                continue;
            }
            int open = findEnclosingOpen(text, key);
            if (open < 0) {
                continue;
            }
            int close = findObjectEnd(text, open);
            if (close < 0) {
                return null;
            }
            return new int[]{open, close + 1};
        }
    }

    private static ParsedString decodeString(String text, int quotePos) {
        StringBuilder sb = new StringBuilder();
        int i = quotePos + 1;
        while (i < text.length()) {
            char c = text.charAt(i++);
            if (c == '"') {
                return new ParsedString(sb.toString(), i);
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i >= text.length()) {
                return null;
            }
            char e = text.charAt(i++);
            switch (e) {
                case '"':
                    sb.append('"');
                    break;
                case '\\':
                    sb.append('\\');
                    break;
                case '/':
                    sb.append('/');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'u':
                    if (i + 4 > text.length()) {
                        return null;
                    }
                    try {
                        sb.append((char) Integer.parseInt(text.substring(i, i + 4), 16));
                    } catch (NumberFormatException ex) {
                        return null;
                    }
                    i += 4;
                    break;
                default:
                    sb.append(e);
                    break;
            }
        }
        return null;
    }

    private static int findEnclosingOpen(String text, int keyIndex) {
        // Walk back to the '{' that opens this object, skipping quoted strings.
        for (int j = keyIndex - 1; j >= 0; j--) {
            if (text.charAt(j) == '{' && !isInsideString(text, j)) {
                return j;
            }
        }
        return -1;
    }

    private static boolean isInsideString(String text, int index) {
        boolean inString = false;
        for (int i = 0; i < index; i++) {
            char c = text.charAt(i);
            if (inString && c == '\\') {
                i++;
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
        }
        return inString;
    }

    private static int findObjectEnd(String text, int open) {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int skipWhitespace(String text, int i) {
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isValueEnd(String text, int i) {
        if (i >= text.length()) {
            return true;
        }
        char c = text.charAt(i);
        return c == ',' || c == '}' || c == ']' || Character.isWhitespace(c);
    }
}
