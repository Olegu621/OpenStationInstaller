package dev.openstation.installer.ble;

import java.io.ByteArrayOutputStream;

/**
 * Reassembles the station's {@code wifiList} JSON when it arrives in several GATT reads.
 *
 * <p>Hardware run 10:23 showed a 545-byte wifiList delivered as a 512-byte prefix and a
 * 33-byte tail. Matching each chunk alone loses an SSID in the tail or split across the
 * boundary. Chunks are accumulated until the closing bracket arrives; a new list start
 * resets a partial buffer, and an oversized buffer is dropped.</p>
 */
public final class WifiListAssembler {

    /** Upper bound for one list; the real value is a few hundred bytes. */
    static final int CAP_BYTES = 64 * 1024;

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    /** Number of bytes accumulated for the current list. */
    public int size() {
        return buffer.size();
    }

    public void reset() {
        buffer.reset();
    }

    /**
     * Appends one GATT chunk.
     *
     * @return the complete payload once the JSON array closes (buffer is reset), or null
     *         when more chunks are needed
     */
    public byte[] append(byte[] chunk) {
        if (chunk == null || chunk.length == 0) {
            return null;
        }
        if (buffer.size() > 0 && looksLikeWifiListStart(chunk)) {
            buffer.reset();
        }
        if (buffer.size() + chunk.length > CAP_BYTES) {
            buffer.reset();
        }
        if (chunk.length > CAP_BYTES) {
            return null;
        }
        buffer.write(chunk, 0, chunk.length);
        byte[] assembled = buffer.toByteArray();
        if (!looksLikeCompleteWifiList(assembled)) {
            return null;
        }
        buffer.reset();
        return assembled;
    }

    /** True when a chunk looks like the start of the JSON wifiList array. */
    private static boolean looksLikeWifiListStart(byte[] chunk) {
        int limit = Math.min(chunk.length, 24);
        for (int i = 0; i < limit; i++) {
            if (chunk[i] == '[') {
                int j = i + 1;
                while (j < chunk.length && Character.isWhitespace((char) chunk[j])) {
                    j++;
                }
                return j < chunk.length && chunk[j] == '{';
            }
        }
        return false;
    }

    /** True when the payload ends with the closing bracket of the array. */
    private static boolean looksLikeCompleteWifiList(byte[] payload) {
        for (int i = payload.length - 1; i >= 0; i--) {
            byte b = payload[i];
            if (b == ' ' || b == '\n' || b == '\r' || b == '\t') {
                continue;
            }
            return b == ']';
        }
        return false;
    }
}
