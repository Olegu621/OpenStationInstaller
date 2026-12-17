package dev.openstation.installer.ble;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Encodes the {@code connect} write payload for the station's BLE provisioning service.
 *
 * <p>The write is a JSON string {@code {"plaintext":"<base64>"}}. The base64 decodes to the
 * compact credentials record the station's native
 * {@code decryptBlePlainTextCredentials} parses (the station code reads the type byte, then
 * length-prefixed strings at fixed offsets — verified in {@code libquasar_daemons.so} at
 * {@code 0x3954b1c}); it is <b>not</b> a protobuf. The official phone app builds the same
 * record in {@code tw2.c}:
 * <pre>
 *   byte  wifi_type        OPEN=0, WEP=1, WPA=2, UNKNOWN=3, NONE=4 (wire values)
 *   if type != NONE:
 *     if type == UNKNOWN: int16 LE ssid_hash_code ({@code String.hashCode(ssid) % 32767})
 *     else:               byte length + SSID (UTF-8)
 *     byte length + password (UTF-8, may be empty)
 *   byte length + x_token_code (UTF-8, may be empty)
 * </pre>
 *
 * <p>All lengths are single unsigned bytes; the caller keeps SSIDs, passwords and tokens
 * under 256 bytes. Pure Java (API 26+ for {@link Base64}), no Android dependencies.
 */
public final class BleCredentialsCodec {

    // Wire values as the station's native parser at 0x3954b1c decodes them:
    // raw 0 -> OPEN, raw 1 -> WEP, raw 2 -> WPA, raw 3 -> UNKNOWN, raw 4 -> NONE.
    // They are NOT the protobuf ModelObjects.WifiType numbers (WEP=0, WPA=1, OPEN=2,
    // UNKNOWN=3, NONE=4); the parser swaps open/wep/wpa when it fills its result struct.
    // The official app agrees once its app-side indices are mapped: it calls
    // tw2.c(1, …) for "open" and tw2.c(3, …) for "wpa", and tw2.c itself turns index
    // 1 into wire byte 0 and index 3 into wire byte 2.
    public static final int WIFI_TYPE_OPEN = 0;
    public static final int WIFI_TYPE_WEP = 1;
    public static final int WIFI_TYPE_WPA = 2;
    public static final int WIFI_TYPE_UNKNOWN = 3;
    public static final int WIFI_TYPE_NONE = 4;

    private BleCredentialsCodec() {
    }

    /**
     * Serializes the credentials record. {@code wifiType} is the wire value (use one of the
     * {@code WIFI_TYPE_*} constants); {@code ssidHashCode} is only emitted for
     * {@link #WIFI_TYPE_UNKNOWN} and is the wire value from {@link #ssidHashCode(String)}.
     */
    public static byte[] encodeTlv(String ssid, String password, int wifiType,
                                   int ssidHashCode, String xTokenCode) {
        if (wifiType < WIFI_TYPE_OPEN || wifiType > WIFI_TYPE_NONE) {
            throw new IllegalArgumentException("wifiType " + wifiType);
        }
        String ssidValue = ssid == null ? "" : ssid;
        String passwordValue = password == null ? "" : password;
        String tokenValue = xTokenCode == null ? "" : xTokenCode;

        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write(wifiType);
        if (wifiType != WIFI_TYPE_NONE) {
            if (wifiType == WIFI_TYPE_UNKNOWN) {
                // tw2.c putShort on a little-endian buffer: two low bytes of the remainder.
                out.write(ssidHashCode & 0xFF);
                out.write((ssidHashCode >>> 8) & 0xFF);
            } else {
                if (ssidValue.isEmpty()) {
                    throw new IllegalArgumentException("SSID must not be empty");
                }
                writeSized(out, ssidValue);
            }
            writeSized(out, passwordValue);
        }
        writeSized(out, tokenValue);
        return out.toByteArray();
    }

    /**
     * The {@code ssid_hash_code} the station expects on the wire: the classic Java string
     * hash reduced to a signed remainder modulo 32767, matching the station's native
     * {@code calcSsidHashcode} (the sign follows the dividend, as in Java/C remainder).
     */
    public static int ssidHashCode(String ssid) {
        return ssid.hashCode() % 32767;
    }

    /**
     * Builds the full {@code connect} write string: {@code {"plaintext":"<base64>"}} with
     * WPA as the Wi-Fi type (the station's direct path: SSID + password, host-side
     * {@code hidden=true}), {@code String.hashCode(ssid) % 32767} as the ssid hash code,
     * no x-token. Standard Base64 without line wrapping.
     */
    public static String plaintextJson(String ssid, String password) {
        return plaintextJson(ssid, password, "");
    }

    /**
     * Same envelope as {@link #plaintextJson(String, String)}, with the x-token carried in
     * the trailing length-prefixed field. An empty token is written as a zero length.
     */
    public static String plaintextJson(String ssid, String password, String xTokenCode) {
        return plaintextJson(ssid, password, xTokenCode, WIFI_TYPE_WPA);
    }

    /**
     * Same envelope with an explicit wire wifi type. {@link #WIFI_TYPE_UNKNOWN} is the
     * shape the official app's plaintext fallback (its {@code tw2.c(4, …)} call, the
     * developer-peripheral path) sends: no SSID, a 2-byte SSID hash instead. On the
     * station this selects the scan-list path — it hashes each SSID from its own scan and
     * uses that scan entry's security with {@code hidden=false}, so it does not depend on
     * the host-side direct-path guess.
     */
    public static String plaintextJson(String ssid, String password, String xTokenCode,
                                       int wifiType) {
        return plaintextJsonForRecord(encodeTlv(ssid, password, wifiType,
                ssidHashCode(ssid == null ? "" : ssid), xTokenCode));
    }

    /**
     * Wraps an already-built TLV record in the {@code {"plaintext":"<base64>"}} envelope.
     * The production writer builds its record once and wraps that same array, so the bytes
     * dumped to the journal are the bytes on the wire — not a second encoding that could
     * drift from them.
     */
    public static String plaintextJsonForRecord(byte[] record) {
        String base64 = Base64.getEncoder().encodeToString(record);
        return "{\"plaintext\":\"" + base64 + "\"}";
    }

    /** The official plaintext shape: UNKNOWN type, SSID hash, password, empty token. */
    public static String plaintextJsonUnknown(String ssid, String password) {
        return plaintextJson(ssid, password, "", WIFI_TYPE_UNKNOWN);
    }

    /**
     * The raw TLV record (before the base64/JSON envelope) for a wire type, for journal
     * hex dumps. Produces exactly the bytes {@link #plaintextJson(String, String, String,
     * int)} base64-encodes, including the SSID hash for {@link #WIFI_TYPE_UNKNOWN}.
     */
    public static byte[] tlvRecord(String ssid, String password, String xTokenCode,
                                   int wifiType) {
        return encodeTlv(ssid, password, wifiType,
                ssidHashCode(ssid == null ? "" : ssid), xTokenCode);
    }

    /** UTF-8 bytes of {@link #plaintextJson(String, String)} for a GATT write. */
    public static byte[] plaintextJsonBytes(String ssid, String password) {
        return plaintextJsonBytes(ssid, password, "");
    }

    /** UTF-8 bytes of {@link #plaintextJson(String, String, String)} for a GATT write. */
    public static byte[] plaintextJsonBytes(String ssid, String password, String xTokenCode) {
        return plaintextJson(ssid, password, xTokenCode).getBytes(StandardCharsets.UTF_8);
    }

    /** UTF-8 bytes of {@link #plaintextJsonUnknown(String, String)} for a GATT write. */
    public static byte[] plaintextJsonBytesUnknown(String ssid, String password) {
        return plaintextJsonUnknown(ssid, password).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeSized(ByteArrayOutputStream out, String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > 255) {
            throw new IllegalArgumentException("field longer than 255 bytes: " + utf8.length);
        }
        out.write(utf8.length);
        out.write(utf8, 0, utf8.length);
    }
}
