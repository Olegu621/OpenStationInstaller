package dev.openstation.installer.net;

import android.content.Context;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Starts and stops the phone's Wi-Fi hotspot on the root path.
 *
 * <p>The actual work happens in {@link HotspotShell}, which is launched as root through
 * {@code app_process} with this APK on the classpath. The shell process configures a
 * 2.4 GHz WPA2 SoftAP and enables tethering, then reports the tethered interface name.</p>
 *
 * <p>{@link #start(String, String)} blocks on the calling thread (one {@code su -c} run, up to
 * 45 s) and returns the tethered interface name; call it from a worker thread.</p>
 */
public final class HotspotController {

    private static final String MAIN_CLASS = "dev.openstation.installer.net.HotspotShell";
    private static final String APP_PROCESS = "/system/bin/app_process";
    private static final String APP_PROCESS_DIR = "/system/bin";

    private static final String TETHERED_IFACE_PREFIX = "TETHERED_IFACE=";
    private static final String TETHERING_FAILED = "TETHERING_FAILED";

    private static final int START_TIMEOUT_SECONDS = 50;
    private static final int STOP_TIMEOUT_SECONDS = 20;
    private static final int QUERY_TIMEOUT_SECONDS = 15;

    /**
     * Tethering reports the AP interface as soon as it exists, which can be before its IPv4
     * address is assigned; poll for up to 40 attempts x 250 ms (~10 s) before giving up.
     */
    private static final int GATEWAY_POLL_ATTEMPTS = 40;
    private static final long GATEWAY_POLL_INTERVAL_MILLIS = 250L;

    private static final Pattern INET_PATTERN =
            Pattern.compile("\\binet\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})/");

    private final Context context;
    private final String classpathArgument;
    private final Map<String, String> gatewayCache = new ConcurrentHashMap<>();

    public HotspotController(Context ctx) {
        Context application = ctx.getApplicationContext();
        this.context = application != null ? application : ctx;
        this.classpathArgument = RootShell.quote(this.context.getApplicationInfo().sourceDir);
    }

    /**
     * Starts the hotspot, replacing any previous tethering session.
     *
     * @return the tethered Wi-Fi interface name (for example {@code wlan0})
     * @throws IOException when the helper fails, tethering fails, or no interface is reported
     */
    public String start(String ssid, String password) throws Exception {
        gatewayCache.clear();

        RootShell.Result result = RootShell.run(
                command("start", ssid, password), START_TIMEOUT_SECONDS);
        String captured = capturedOutput(result);

        if (result.code != 0) {
            throw new IOException("Hotspot helper exited with code " + result.code
                    + (captured.isEmpty() ? "" : ": " + captured));
        }
        if (captured.contains(TETHERING_FAILED)) {
            throw new IOException("Tethering failed: " + captured);
        }

        String iface = findValue(result.output, TETHERED_IFACE_PREFIX);
        if (iface == null || iface.isEmpty()) {
            throw new IOException("Hotspot helper did not report a tethered interface"
                    + (captured.isEmpty() ? "" : ": " + captured));
        }
        return iface;
    }

    /** Stops tethering. Best effort: all failures are ignored. */
    public void stop() {
        try {
            RootShell.run(command("stop"), STOP_TIMEOUT_SECONDS);
        } catch (Exception ignored) {
            // Best effort by contract; the next start() stops any leftover session anyway.
        } finally {
            gatewayCache.clear();
        }
    }

    /**
     * Returns the IPv4 address of {@code iface} (the hotspot gateway), or {@code null} when
     * it cannot be determined. Successful lookups are cached per interface.
     *
     * <p>The tethered interface can exist for a moment before its IPv4 address is assigned,
     * so the lookup polls every 250 ms for up to 40 attempts (~10 s) and returns the first
     * address it sees; {@code null} is returned only after that deadline.</p>
     */
    public String gatewayIp(String iface) {
        if (iface == null || iface.isEmpty()) {
            return null;
        }
        String cached = gatewayCache.get(iface);
        if (cached != null) {
            return cached;
        }

        String address = pollGateway(iface, HotspotController::queryGatewayIp, Thread::sleep);
        if (address != null) {
            gatewayCache.put(iface, address);
        }
        return address;
    }

    /** One {@code ip -4 addr show} attempt; returns the interface IPv4 or {@code null}. */
    private static String queryGatewayIp(String iface) {
        RootShell.Result result = RootShell.run(
                "ip -4 addr show " + RootShell.quote(iface), QUERY_TIMEOUT_SECONDS);
        return parseGatewayIp(result.output);
    }

    /** Extracts the first IPv4 address from {@code ip -4 addr} output, or {@code null}. */
    static String parseGatewayIp(String output) {
        if (output == null) {
            return null;
        }
        Matcher matcher = INET_PATTERN.matcher(output);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Polls {@code probe} until it reports an address or the attempt budget is exhausted.
     * Package-private with injectable probe and sleeper so the retry policy is testable
     * off-device; production calls it with {@link #queryGatewayIp} and {@link Thread#sleep}.
     */
    static String pollGateway(String iface, GatewayProbe probe, Sleeper sleeper) {
        for (int attempt = 0; attempt < GATEWAY_POLL_ATTEMPTS; attempt++) {
            String address = probe.probe(iface);
            if (address != null) {
                return address;
            }
            if (attempt + 1 == GATEWAY_POLL_ATTEMPTS) {
                break;
            }
            try {
                sleeper.sleep(GATEWAY_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** Reads the current IPv4 of an interface; {@code null} while it is still unassigned. */
    @FunctionalInterface
    interface GatewayProbe {
        String probe(String iface);
    }

    /** Pause between gateway probes; injectable for tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** True when the helper currently reports {@code iface} as tethered. */
    public boolean isRunning(String iface) {
        if (iface == null || iface.isEmpty()) {
            return false;
        }
        RootShell.Result result = RootShell.run(
                command("interfaces"), QUERY_TIMEOUT_SECONDS);
        if (result.code != 0) {
            return false;
        }
        for (String line : result.output.split("\n")) {
            if (line.trim().equals(TETHERED_IFACE_PREFIX + iface)) {
                return true;
            }
        }
        return false;
    }

    /** Builds: CLASSPATH=<apk> /system/bin/app_process /system/bin <class> <args...>. */
    private String command(String... arguments) {
        StringBuilder command = new StringBuilder();
        command.append("CLASSPATH=").append(classpathArgument)
                .append(' ').append(APP_PROCESS)
                .append(' ').append(APP_PROCESS_DIR)
                .append(' ').append(MAIN_CLASS);
        for (String argument : arguments) {
            command.append(' ').append(RootShell.quote(argument));
        }
        return command.toString();
    }

    private static String findValue(String output, String prefix) {
        if (output == null) {
            return null;
        }
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix)) {
                return trimmed.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private static String capturedOutput(RootShell.Result result) {
        StringBuilder captured = new StringBuilder();
        if (result.output != null && !result.output.trim().isEmpty()) {
            captured.append(result.output.trim());
        }
        if (result.error != null && !result.error.trim().isEmpty()) {
            if (captured.length() > 0) {
                captured.append('\n');
            }
            captured.append(result.error.trim());
        }
        return captured.toString();
    }
}
