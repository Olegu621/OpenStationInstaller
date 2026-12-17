package dev.openstation.installer.ble;

/**
 * Setup status codes carried by the {@code status} characteristic notifications.
 *
 * <p>Notifications are NOT framed: they are raw UTF-8 JSON {@code {"status":<int>}}.
 * This class parses that JSON directly and exposes the decoded code and its classification.
 * Pure Java, no Android dependencies.
 */
public final class SetupStatus {

    public static final int NONE = 0;
    public static final int SOMETHING_WENT_WRONG = 1;
    public static final int CANNOT_CONNECT_TO_THE_WIFI = 2;
    public static final int WRONG_WIFI_PASSWORD = 3;
    public static final int NO_ACCESS_WIFI = 4;
    public static final int NO_ACCESS_ETHERNET = 5;
    public static final int PROTOCOL_NOT_SUPPORTED = 6;
    public static final int GENERIC_BLE_ERROR = 7;

    public static final int STARTED = 100;
    public static final int NETWORK_CONNECT_OK = 101;
    public static final int BACKEND_REGISTER_OK = 102;
    public static final int UPDATE_DOWNLOAD_START = 103;
    public static final int UPDATE_NOT_REQUIRED = 104;
    public static final int UPDATE_DOWNLOAD_FINISH = 105;
    public static final int UPDATE_DOWNLOAD_INTERRUPTED = 106;
    public static final int UPDATE_IS_REQUIRED = 107;
    public static final int CONFIGURATION_FINISHED = 108;
    public static final int OK = 109;

    private static final String STATUS_KEY = "\"status\"";

    private SetupStatus() {
    }

    /**
     * Parses the integer value of the {@code status} key from a notification payload such
     * as {@code {"status":101}}. Whitespace around the value is tolerated.
     *
     * @return the status code, or -1 if the JSON does not contain a valid integer status
     */
    public static int parse(String json) {
        if (json == null) {
            return -1;
        }
        int keyIndex = json.indexOf(STATUS_KEY);
        if (keyIndex < 0) {
            return -1;
        }
        int i = keyIndex + STATUS_KEY.length();
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != ':') {
            return -1;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        if (i < json.length() && (json.charAt(i) == '-' || json.charAt(i) == '+')) {
            i++;
        }
        int digitsStart = i;
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        if (i == digitsStart) {
            return -1;
        }
        try {
            return Integer.parseInt(json.substring(start, i));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Human-readable name of a status code, e.g. {@code NETWORK_CONNECT_OK}. */
    public static String name(int code) {
        switch (code) {
            case NONE:
                return "NONE";
            case SOMETHING_WENT_WRONG:
                return "SOMETHING_WENT_WRONG";
            case CANNOT_CONNECT_TO_THE_WIFI:
                return "CANNOT_CONNECT_TO_THE_WIFI";
            case WRONG_WIFI_PASSWORD:
                return "WRONG_WIFI_PASSWORD";
            case NO_ACCESS_WIFI:
                return "NO_ACCESS_WIFI";
            case NO_ACCESS_ETHERNET:
                return "NO_ACCESS_ETHERNET";
            case PROTOCOL_NOT_SUPPORTED:
                return "PROTOCOL_NOT_SUPPORTED";
            case GENERIC_BLE_ERROR:
                return "GENERIC_BLE_ERROR";
            case STARTED:
                return "STARTED";
            case NETWORK_CONNECT_OK:
                return "NETWORK_CONNECT_OK";
            case BACKEND_REGISTER_OK:
                return "BACKEND_REGISTER_OK";
            case UPDATE_DOWNLOAD_START:
                return "UPDATE_DOWNLOAD_START";
            case UPDATE_NOT_REQUIRED:
                return "UPDATE_NOT_REQUIRED";
            case UPDATE_DOWNLOAD_FINISH:
                return "UPDATE_DOWNLOAD_FINISH";
            case UPDATE_DOWNLOAD_INTERRUPTED:
                return "UPDATE_DOWNLOAD_INTERRUPTED";
            case UPDATE_IS_REQUIRED:
                return "UPDATE_IS_REQUIRED";
            case CONFIGURATION_FINISHED:
                return "CONFIGURATION_FINISHED";
            case OK:
                return "OK";
            default:
                return "UNKNOWN(" + code + ")";
        }
    }

    /** True for the failure statuses 1 through 7 ({@code SOMETHING_WENT_WRONG}..GENERIC_BLE_ERROR}). */
    public static boolean isError(int code) {
        return code >= SOMETHING_WENT_WRONG && code <= GENERIC_BLE_ERROR;
    }

    /**
     * True for the statuses after which the phone-side provisioning wait ends in success,
     * per the verified launch flow: {@code NETWORK_CONNECT_OK} (101),
     * {@code BACKEND_REGISTER_OK} (102), {@code CONFIGURATION_FINISHED} (108) and
     * {@code OK} (109).
     */
    public static boolean isTerminalSuccess(int code) {
        return code == NETWORK_CONNECT_OK
                || code == BACKEND_REGISTER_OK
                || code == CONFIGURATION_FINISHED
                || code == OK;
    }
}
