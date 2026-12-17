package dev.openstation.installer.net.shizuku;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import hev.htproxy.TProxyService;
import rikka.shizuku.Shizuku;

/**
 * Unrooted network mode: builds a Shizuku shell user service that owns a test network and a
 * SoftAP bound to it, then runs HEV plus a SOCKS/DNS redirect in the app process.
 *
 * <p>Traffic flow: station -&gt; SoftAP -&gt; Android tethering -&gt; test TUN -&gt; HEV SOCKS5
 * client -&gt; {@link HotspotSocks} in the app process. DNS (port 53) is redirected to the
 * app's local resolver on {@link #LOCAL_DNS_ADDRESS}:{@link #LOCAL_DNS_PORT}; TCP to the
 * tunnel gateway on port 443/80 is redirected to {@code 127.0.0.1:8443/8080} where
 * {@code QuasarServer} listens. Everything else is connected through the phone's physical
 * network, so the station keeps real internet access.</p>
 *
 * <p>The station learns {@link #TUNNEL_GATEWAY_IP} as its DNS server from the test network
 * and the resolver should answer hijacked names with that address. The caller must:</p>
 * <ul>
 *   <li>start {@code LocalDnsServer} on {@code 127.0.0.1:5354} with
 *       {@code answerIp = ShizukuNetwork.TUNNEL_GATEWAY_IP}, and</li>
 *   <li>start {@code QuasarServer} on {@code 0.0.0.0:8443/8080} and report
 *       {@code localIp = ShizukuNetwork.TUNNEL_GATEWAY_IP}.</li>
 * </ul>
 *
 * <p>{@link #hotspotAddress()} is the SoftAP interface IPv4 (for example
 * {@code 192.168.43.1}) once the network is ready; use it to scan the station subnet,
 * because the station's DHCP address is in that /24, not in {@code 198.18.77.0/24}.
 * {@link #TUNNEL_GATEWAY_IP} is only the DNS answer for hijacked names and the Quasar
 * descriptor {@code localIp}, never the station's subnet.</p>
 *
 * <p>All listener callbacks are delivered on the main thread. If Shizuku is missing or the
 * permission is not granted, {@link #isSupported()} returns {@code false} and
 * {@link #start(String, String)} reports {@link Listener#onFailed} without throwing.</p>
 */
public final class ShizukuNetwork {

    private static final String TAG = "OpenStationShizuku";
    private static final String CONFIG_FILE = "shizuku-tunnel.yml";

    /** Address assigned to the test-network TUN interface. Must match the HEV config. */
    public static final String TUN_ADDRESS = "198.18.77.1";

    /**
     * Address the station is told to use as DNS server and the address hijacked names resolve
     * to. It is inside the test network but not assigned to any interface, so packets to it
     * are routed into the TUN instead of being delivered locally by the kernel.
     */
    public static final String TUNNEL_GATEWAY_IP = "198.18.77.2";

    /** Local resolver address (the app's LocalDnsServer). */
    public static final String LOCAL_DNS_ADDRESS = "127.0.0.1";

    /** Local resolver port (the app's LocalDnsServer). */
    public static final int LOCAL_DNS_PORT = 5354;

    /** Local plain-HTTP Quasar port. */
    public static final int LOCAL_HTTP_PORT = 8080;

    /** Local TLS Quasar port. */
    public static final int LOCAL_HTTPS_PORT = 8443;

    /** Request code for {@link Shizuku#requestPermission(int)}. */
    public static final int REQUEST_PERMISSION_CODE = 20;

    /** Receives progress, readiness and failures on the main thread. */
    public interface Listener {
        void onLog(String message);

        void onReady(String iface, String gatewayIp);

        void onFailed(String message, Throwable error);
    }

    private final Context context;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Shizuku.UserServiceArgs args;
    private final IBinder lifetime = new Binder();
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "shizuku-network");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService monitor =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "shizuku-monitor");
                thread.setDaemon(true);
                return thread;
            });
    private final IShizukuNetworkLog.Stub logSink = new IShizukuNetworkLog.Stub() {
        @Override
        public void log(String message) {
            postLog(message);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            remote = IShizukuNetwork.Stub.asInterface(binder);
            connected.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            remote = null;
            boolean wasRunning = running;
            running = false;
            if (wasRunning && !stopRequested) {
                postFailed("Служба Shizuku отключилась. Запустите Shizuku заново и повторите.",
                        null);
                lifecycle.execute(ShizukuNetwork.this::stopInternal);
            }
        }

        @Override
        public void onNullBinding(ComponentName name) {
            bindError = "Shizuku не создал UserService (onNullBinding)";
            connected.countDown();
        }
    };

    private volatile IShizukuNetwork remote;
    private volatile CountDownLatch connected = new CountDownLatch(1);
    private volatile String bindError = "";
    private volatile boolean bound;
    private volatile boolean starting;
    private volatile boolean running;
    private volatile boolean stopRequested;
    private volatile String iface;
    private volatile String hotspotAddress = "";
    private volatile Network physical;
    private volatile ScheduledFuture<?> monitorTask;
    private volatile int notReadyCount;
    private long physicalLostAt;
    private final AtomicBoolean monitorFailure = new AtomicBoolean();
    private final AtomicBoolean stopQueued = new AtomicBoolean();
    private final CountDownLatch stopDone = new CountDownLatch(1);
    private volatile boolean tproxyStarted;
    private volatile boolean configWritten;

    /** Set while any ShizukuNetwork in this process still has a queued or running stop. */
    private static final AtomicBoolean GLOBAL_STOPPING = new AtomicBoolean(false);
    /** Counts overlapping stops across instances: only the last finisher clears the flag. */
    private static final AtomicInteger ACTIVE_STOPS = new AtomicInteger(0);
    /** Makes increment/set and decrement/clear atomic across instances. */
    private static final Object STOP_LOCK = new Object();

    // Owned by the single lifecycle thread; socks and packets are also read by the monitor.
    private volatile HotspotSocks socks;
    private volatile TunPacketBridge packets;
    private ParcelFileDescriptor tun;

    public ShizukuNetwork(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.args = new Shizuku.UserServiceArgs(
                new ComponentName(context, ShizukuNetworkService.class))
                .daemon(false)
                .processNameSuffix("network")
                .tag("openstation-network")
                .version(1000006);
    }

    /** True when Shizuku is running, its binder is alive and this app is allowed to use it. */
    public boolean isSupported() {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        try {
            if (!Shizuku.pingBinder()) {
                return false;
            }
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            log("Проверка Shizuku не удалась: " + message(t));
            return false;
        }
    }

    /** Asks the Shizuku manager for the API permission. The result arrives asynchronously. */
    public void requestPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                log("Shizuku не запущен. Запустите Shizuku (или Shevery) и повторите");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log("Доступ Shizuku уже выдан");
                return;
            }
            Shizuku.requestPermission(REQUEST_PERMISSION_CODE);
        } catch (Throwable t) {
            log("Запрос доступа Shizuku не удался: " + message(t));
        }
    }

    /**
     * Starts the Shizuku network asynchronously. Reports {@link Listener#onReady} with the
     * hotspot interface and {@link #TUNNEL_GATEWAY_IP}, or {@link Listener#onFailed}.
     */
    public void start(String ssid, String password) {
        synchronized (this) {
            if (stopQueued.get() || stopRequested) {
                postLog("Сеть Shizuku уже остановлена");
                return;
            }
            if (GLOBAL_STOPPING.get()) {
                postFailed("Предыдущая сеть Shizuku ещё останавливается — повторите установку",
                        null);
                return;
            }
            if (starting || running) {
                postLog("Сеть Shizuku уже запущена или запускается");
                return;
            }
            starting = true;
            stopRequested = false;
        }
        String networkSsid = ssid == null ? "" : ssid;
        String networkPassword = password == null ? "" : password;
        lifecycle.execute(() -> {
            try {
                String hotspotInterface = startBlocking(networkSsid, networkPassword);
                if (stopRequested) {
                    stopInternal();
                    postLog("Запуск Shizuku остановлен по запросу");
                    return;
                }
                iface = hotspotInterface;
                running = true;
                monitorFailure.set(false);
                notReadyCount = 0;
                physicalLostAt = 0L;
                monitorTask = monitor.scheduleWithFixedDelay(
                        ShizukuNetwork.this::monitorTick, 2L, 2L, TimeUnit.SECONDS);
                postLog("Сеть Shizuku готова: интерфейс " + hotspotInterface
                        + ", DNS " + TUNNEL_GATEWAY_IP + ":53, локальные серверы "
                        + LOCAL_DNS_ADDRESS + ":" + LOCAL_DNS_PORT + ", "
                        + LOCAL_HTTP_PORT + "/" + LOCAL_HTTPS_PORT);
                postReady(hotspotInterface, TUNNEL_GATEWAY_IP);
            } catch (Throwable t) {
                stopInternal();
                if (stopRequested) {
                    postLog("Запуск Shizuku остановлен: " + message(t));
                } else {
                    postFailed(message(t), t);
                }
            } finally {
                synchronized (this) {
                    starting = false;
                }
            }
        });
    }

    /**
     * Stops the hotspot, HEV, the SOCKS server and the test network.
     *
     * <p>Asynchronous by design: the binder call to the user service is made on the lifecycle
     * thread inside {@link #stopInternal()}, never on the caller's thread. The service's
     * {@code stop()} and {@code startHotspot()} are synchronized, so a synchronous call here
     * could block a UI thread for up to 20 seconds while the hotspot is starting.</p>
     */
    public void stop() {
        stopRequested = true;
        if (stopQueued.compareAndSet(false, true)) {
            synchronized (STOP_LOCK) {
                ACTIVE_STOPS.incrementAndGet();
                GLOBAL_STOPPING.set(true);
            }
            try {
                lifecycle.execute(() -> {
                    try {
                        stopInternal();
                    } finally {
                        stopDone.countDown();
                        synchronized (STOP_LOCK) {
                            if (ACTIVE_STOPS.decrementAndGet() == 0) {
                                GLOBAL_STOPPING.set(false);
                            }
                        }
                        lifecycle.shutdown();
                    }
                });
            } catch (RuntimeException e) {
                stopDone.countDown();
                synchronized (STOP_LOCK) {
                    if (ACTIVE_STOPS.decrementAndGet() == 0) {
                        GLOBAL_STOPPING.set(false);
                    }
                }
                postLog("Очередь остановки Shizuku недоступна: " + message(e));
            }
        }
    }

    /**
     * Waits for the teardown queued by {@link #stop()} so a retry cannot create a new
     * TProxy/config/hotspot while the previous instance is still stopping it.
     */
    public boolean awaitStopped(long timeout, TimeUnit unit) throws InterruptedException {
        return stopDone.await(timeout, unit);
    }

    public boolean isRunning() {
        return running && !stopRequested;
    }

    /**
     * IPv4 address of the SoftAP interface (the gateway of the station's DHCP subnet, for
     * example {@code 192.168.43.1}). Use it to scan for the station, never
     * {@link #TUNNEL_GATEWAY_IP}. Non-null once the network is ready; may be an empty string
     * if the interface address could not be read.
     */
    public String hotspotAddress() {
        return isRunning() ? hotspotAddress : null;
    }

    /**
     * Address the station must use for DNS and for hijacked Quasar connections (the test
     * network side). Non-null once the network is ready; also delivered through
     * {@link Listener#onReady}. Not the station's subnet gateway — use
     * {@link #hotspotAddress()} for that.
     */
    public String gatewayIp() {
        return isRunning() ? TUNNEL_GATEWAY_IP : null;
    }

    /**
     * Raw status JSON from the shell service. Besides routing state it carries the SoftAP
     * readback ({@code ap_ssid}, {@code ap_band}, {@code ap_security}, {@code clients}) —
     * what Android actually stored, not what the app requested. Runs synchronously — call
     * it on a worker thread.
     */
    public String statusJson() throws Exception {
        IShizukuNetwork service = remote;
        if (!isRunning() || service == null) {
            throw new IOException("Сеть Shizuku не запущена");
        }
        return service.status();
    }

    /**
     * End-to-end check of the tunnel from the shell service: hijacked names must resolve to
     * {@link #TUNNEL_GATEWAY_IP} over UDP and TCP, IPv6 answers must be empty, ordinary DNS
     * must still work, and a {@code HEAD /generate_204} on the Quasar port must return
     * {@code HTTP/1.1 204 No Content}. Runs synchronously — call it on a worker thread.
     *
     * @return the service's JSON result; throws if any check fails
     */
    public String probe() throws Exception {
        IShizukuNetwork service = remote;
        if (!isRunning() || service == null) {
            throw new IOException("Сеть Shizuku не запущена");
        }
        return service.probe();
    }

    /**
     * IPv4 neighbour table of the hotspot interface as reported by {@code ip -4 neigh show}.
     * The station appears here once it has associated and completed DHCP. Runs synchronously
     * — call it on a worker thread.
     */
    public String neighbors() throws Exception {
        IShizukuNetwork service = remote;
        String networkInterface = iface;
        if (!isRunning() || service == null || networkInterface == null) {
            throw new IOException("Сеть Shizuku не запущена");
        }
        return service.neighbors(networkInterface);
    }

    /**
     * Packet counters of the app-side TUN bridge: {@code {client→engine packets,
     * engine→client packets, client→engine bytes, engine→client bytes}}. These count what
     * actually crossed the tunnel, so a station that never sends a packet did not reach the
     * AP stack at all. Returns {@code null} when the bridge is not running.
     */
    public long[] tunnelStats() {
        TunPacketBridge bridge = packets;
        return bridge == null ? null : bridge.stats();
    }

    /**
     * Diagnostics from the shell service while the SoftAP is up: the AP interface sysfs
     * counters, {@code ip neigh} tables, the SoftAP/tethering sections of {@code dumpsys},
     * and hostapd/wpa_supplicant logcat lines. This is what distinguishes "station never
     * associated" from "associated but failed authentication/DHCP". Runs synchronously —
     * call it on a worker thread.
     */
    public String apTelemetry() throws Exception {
        IShizukuNetwork service = remote;
        if (!isRunning() || service == null) {
            throw new IOException("Сеть Shizuku не запущена");
        }
        return service.apTelemetry();
    }

    // ------------------------------------------------------------------ start sequence

    private String startBlocking(String ssid, String password) throws Exception {
        if (Build.VERSION.SDK_INT < 33) {
            throw new IOException("Режим Shizuku требует Android 13 и новее");
        }
        if (!isSupported()) {
            throw new IOException("Shizuku не запущен или приложению не выдан доступ. "
                    + "Запустите Shizuku (или Shevery) и разрешите доступ "
                    + "OpenStation Installer.");
        }
        if (!Process.is64Bit()
                || !Arrays.asList(Build.SUPPORTED_64_BIT_ABIS).contains("arm64-v8a")) {
            throw new IOException("Режим Shizuku требует 64-битное ARM-устройство "
                    + "(arm64-v8a)");
        }
        if (ssid.isEmpty() || ssid.length() > 32) {
            throw new IOException("SSID точки доступа должен быть длиной от 1 до 32 символов");
        }
        if (password.length() < 8 || password.length() > 63) {
            throw new IOException("Пароль точки доступа должен быть длиной от 8 до 63 "
                    + "символов");
        }

        ConnectivityManager connectivityManager =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = connectivityManager == null
                ? null : connectivityManager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null
                ? null : connectivityManager.getNetworkCapabilities(active);
        if (active == null || !usable(capabilities)) {
            if (capabilities != null
                    && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                throw new IOException("Отключите VPN на телефоне для режима Shizuku");
            }
            throw new IOException("Нужно активное интернет-соединение без другого VPN "
                    + "на телефоне");
        }
        physical = active;
        log("Исходящая сеть телефона: " + active);

        connected = new CountDownLatch(1);
        bindError = "";
        bound = true;
        new Handler(Looper.getMainLooper()).post(() -> {
            if (stopRequested) {
                bound = false;
                connected.countDown();
                return;
            }
            try {
                Shizuku.bindUserService(args, connection);
            } catch (Throwable t) {
                bound = false;
                bindError = t.getClass().getSimpleName() + ": " + t.getMessage();
                connected.countDown();
                postLog("bindUserService не удался: " + bindError);
            }
        });
        if (!connected.await(15L, TimeUnit.SECONDS)) {
            throw new IOException("Не удалось запустить UserService Shizuku за 15 секунд. "
                    + bindError + " Проверьте журнал менеджера. На MediaTek попробуйте "
                    + "форк Shizuku с исправлением UserService.");
        }
        IShizukuNetwork service = remote;
        if (service == null) {
            throw new IOException("Не удалось подключиться к UserService Shizuku. "
                    + bindError);
        }
        checkStop();

        ParcelFileDescriptor prepared = service.prepare(TUNNEL_GATEWAY_IP, lifetime, logSink);
        if (prepared == null) {
            throw new IOException("Shizuku не вернул TUN");
        }
        tun = prepared;
        checkStop();

        String user = UUID.randomUUID().toString();
        String socksPassword = UUID.randomUUID().toString();
        HotspotSocks localSocks = new HotspotSocks(physical, LOCAL_DNS_ADDRESS,
                LOCAL_DNS_PORT, TUNNEL_GATEWAY_IP, LOCAL_HTTPS_PORT, LOCAL_HTTP_PORT,
                user, socksPassword, this::postLog);
        socks = localSocks;
        localSocks.start();
        checkStop();

        File config = new File(context.getCacheDir(), CONFIG_FILE);
        writeTunnelConfig(config, localSocks.port(), user, socksPassword);
        TunPacketBridge bridge = new TunPacketBridge(tun, this::postLog);
        packets = bridge;
        bridge.start();
        if (!TProxyService.TProxyStartService(config.getAbsolutePath(), bridge.fd())) {
            throw new IOException("Не удалось запустить HEV TUN");
        }
        tproxyStarted = true;
        Thread.sleep(150L);
        if (!TProxyService.TProxyIsRunning()) {
            throw new IOException("HEV завершился при запуске");
        }
        checkStop();

        String status = service.startHotspot(ssid, password);
        String hotspotInterface;
        try {
            JSONObject parsed = new JSONObject(status);
            hotspotInterface = parsed.getString("interface");
            hotspotAddress = parsed.optString("address", "");
        } catch (Exception e) {
            throw new IOException("Shizuku вернул неверный статус хотспота: " + status, e);
        }
        if (hotspotInterface == null || hotspotInterface.isEmpty()) {
            throw new IOException("Shizuku не сообщил имя интерфейса точки доступа");
        }
        checkStop();
        return hotspotInterface;
    }

    private void checkStop() throws IOException {
        if (stopRequested) {
            throw new IOException("Запуск Shizuku отменён");
        }
    }

    // ------------------------------------------------------------------ monitoring

    /**
     * Periodic liveness check while the network is running, ported from the reference
     * {@code ShizukuNetwork.check()}: catches a dead HEV engine, a stopped packet bridge, a
     * hotspot route the user service reports as lost ({@code error} / {@code !ready}), and
     * moves outbound SOCKS connections to a new phone network on Wi-Fi/LTE switches.
     */
    private void monitorTick() {
        if (stopRequested || !running) {
            return;
        }
        refreshPhysical();
        if (monitorFailure.get()) {
            return;
        }
        try {
            if (!TProxyService.TProxyIsRunning()) {
                failAndStop("Сетевой движок Shizuku остановился", null);
                return;
            }
        } catch (Throwable t) {
            failAndStop("Проверка сетевого движка Shizuku не удалась: " + message(t), t);
            return;
        }
        TunPacketBridge bridge = packets;
        if (bridge != null && !bridge.error().isEmpty()) {
            failAndStop("Пакетный мост Shizuku остановился: " + bridge.error(), null);
            return;
        }
        IShizukuNetwork service = remote;
        if (service == null) {
            return;
        }
        String json;
        try {
            json = service.status();
        } catch (Throwable t) {
            failAndStop("Служба Shizuku не отвечает: " + message(t), t);
            return;
        }
        try {
            JSONObject parsed = new JSONObject(json);
            String error = parsed.optString("error", "");
            if (!error.isEmpty()) {
                failAndStop(error, null);
                return;
            }
            if (parsed.optBoolean("ready", false)) {
                notReadyCount = 0;
            } else if (++notReadyCount >= 3) {
                failAndStop("Сеть Shizuku не готова: " + statusSummary(parsed), null);
            }
        } catch (Exception e) {
            failAndStop("Не удалось разобрать статус Shizuku: " + statusSummarySafe(json), e);
        }
    }

    /** Log-safe subset of the service status; never includes credentials or passphrases. */
    private static String statusSummary(JSONObject s) {
        return "ready=" + s.optBoolean("ready", false)
                + " iface=" + s.optString("interface", "?")
                + " addr=" + s.optString("address", "?")
                + " upstream=" + s.optString("upstream", "?")
                + " route_pending=" + s.optBoolean("route_pending", false)
                + " error=" + s.optString("error", "");
    }

    private static String statusSummarySafe(String raw) {
        try {
            return statusSummary(new JSONObject(raw));
        } catch (Exception ignored) {
            return "malformed status";
        }
    }

    /** Follows the phone's active network; a new one takes over all new SOCKS connections. */
    private void refreshPhysical() {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(
                    Context.CONNECTIVITY_SERVICE);
            Network active = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities capabilities =
                    active == null ? null : manager.getNetworkCapabilities(active);
            if (capabilities != null
                    && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                failAndStop("Отключите VPN на телефоне для режима Shizuku", null);
                return;
            }
            Network current = physical;
            if (active != null && usable(capabilities) && !active.equals(current)) {
                physical = active;
                physicalLostAt = 0L;
                HotspotSocks currentSocks = socks;
                if (currentSocks != null) {
                    currentSocks.updatePhysical(active);
                }
                log("Исходящие соединения переведены на новую сеть телефона: " + active);
                return;
            }
            if (current != null && manager != null
                    && usable(manager.getNetworkCapabilities(current))) {
                physicalLostAt = 0L;
                return;
            }
            if (physicalLostAt == 0L) {
                physicalLostAt = SystemClock.elapsedRealtime();
            } else if (SystemClock.elapsedRealtime() - physicalLostAt > 15000L) {
                failAndStop("На телефоне нет исходящей интернет-сети более 15 секунд", null);
            }
        } catch (Throwable t) {
            log("Проверка активной сети не удалась: " + message(t));
        }
    }

    /** Reports a runtime failure once and schedules the regular teardown on the lifecycle thread. */
    private void failAndStop(String text, Throwable error) {
        if (stopRequested || !running) {
            return;
        }
        if (!monitorFailure.compareAndSet(false, true)) {
            return;
        }
        postFailed(text, error);
        lifecycle.execute(this::stopInternal);
    }

    private void writeTunnelConfig(File file, int socksPort, String user,
                                          String password) throws IOException {
        String yaml = "tunnel:\n"
                + "  offload:\n"
                + "    tso: false\n"
                + "    uso: false\n"
                + "    jumbo: false\n"
                + "  mtu: 1500\n"
                + "  ipv4: " + TUN_ADDRESS + "\n"
                + "  icmp: 'reply'\n"
                + "socks5:\n"
                + "  address: 127.0.0.1\n"
                + "  port: " + socksPort + "\n"
                + "  username: '" + user + "'\n"
                + "  password: '" + password + "'\n"
                + "  udp: 'udp'\n"
                + "misc:\n"
                + "  max-session-count: 256\n"
                + "  log-level: warn\n";
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(yaml.getBytes(StandardCharsets.UTF_8));
            configWritten = true;
        }
    }

    // ------------------------------------------------------------------ stop sequence

    private void stopInternal() {
        monitorFailure.set(true);
        ScheduledFuture<?> task = monitorTask;
        monitorTask = null;
        if (task != null) {
            task.cancel(false);
        }
        monitor.shutdownNow();
        IShizukuNetwork service = remote;
        if (service != null) {
            try {
                service.stop();
            } catch (Throwable t) {
                log("Остановка службы Shizuku: " + message(t));
            }
        }
        try {
            if (tproxyStarted) {
                TProxyService.TProxyStopService();
                tproxyStarted = false;
            }
        } catch (Throwable t) {
            log("TProxyStopService: " + message(t));
        }
        TunPacketBridge bridge = packets;
        packets = null;
        if (bridge != null) {
            bridge.close();
        }
        HotspotSocks localSocks = socks;
        socks = null;
        if (localSocks != null) {
            localSocks.close();
        }
        ParcelFileDescriptor descriptor = tun;
        tun = null;
        if (descriptor != null) {
            try {
                descriptor.close();
            } catch (IOException e) {
                log("Закрытие TUN: " + e.getMessage());
            }
        }
        File config = new File(context.getCacheDir(), CONFIG_FILE);
        if (configWritten && config.exists() && !config.delete()) {
            log("Не удалось удалить " + config.getAbsolutePath());
        }
        configWritten = false;
        if (bound) {
            bound = false;
            final ServiceConnection current = connection;
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Shizuku.unbindUserService(args, current, true);
                } catch (Throwable t) {
                    log("unbindUserService: " + message(t));
                }
            });
        }
        remote = null;
        running = false;
        iface = null;
        hotspotAddress = "";
    }

    // ------------------------------------------------------------------ helpers

    private static boolean usable(NetworkCapabilities capabilities) {
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                && !capabilities.hasTransport(7); // TRANSPORT_TEST (system API constant)
    }

    private static String message(Throwable t) {
        Throwable cause = t;
        while (cause instanceof java.lang.reflect.InvocationTargetException
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String text = cause.getMessage();
        return text == null || text.trim().isEmpty()
                ? cause.getClass().getSimpleName() : text;
    }

    private void log(String message) {
        Log.i(TAG, message);
        postLog(message);
    }

    private void postLog(String message) {
        mainHandler.post(() -> {
            Listener current = listener;
            if (current != null) {
                current.onLog(message);
            }
        });
    }

    private void postReady(String networkInterface, String gateway) {
        mainHandler.post(() -> {
            Listener current = listener;
            if (current != null) {
                current.onReady(networkInterface, gateway);
            }
        });
    }

    private void postFailed(String message, Throwable error) {
        Log.w(TAG, message, error);
        mainHandler.post(() -> {
            Listener current = listener;
            if (current != null) {
                current.onFailed(message, error);
            }
        });
    }
}
