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
 */
public final class StationWifiList {

    private StationWifiList() {
    }

    /**
     * True when the station's JSON contains an entry for {@code ssid}. The quoted-name
     * comparison, unlike a bare {@code contains}, cannot match a longer SSID by prefix.
     */
    public static boolean mentions(byte[] value, String ssid) {
        if (value == null || value.length == 0 || ssid == null || ssid.isEmpty()) {
            return false;
        }
        return new String(value, StandardCharsets.UTF_8).contains("\"" + ssid + "\"");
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
        int at = text.indexOf("\"" + ssid + "\"");
        if (at < 0) {
            return null;
        }
        int open = text.lastIndexOf('{', at);
        int close = text.indexOf('}', at);
        if (open < 0 || close < 0) {
            return null;
        }
        String entry = text.substring(open, close);
        if (entry.contains("\"secure\":true")) {
            return Boolean.TRUE;
        }
        if (entry.contains("\"secure\":false")) {
            return Boolean.FALSE;
        }
        return null;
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
}
