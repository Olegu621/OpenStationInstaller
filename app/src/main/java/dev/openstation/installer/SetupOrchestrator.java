package dev.openstation.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.openstation.installer.ble.BleProvisioner;
import dev.openstation.installer.ble.BleProvisioningListener;
import dev.openstation.installer.ble.SetupReport;
import dev.openstation.installer.ble.SetupStatus;
import dev.openstation.installer.ble.StationWifiList;
import dev.openstation.installer.net.HotspotController;
import dev.openstation.installer.net.LocalDnsServer;
import dev.openstation.installer.net.QuasarEndpoints;
import dev.openstation.installer.net.QuasarServer;
import dev.openstation.installer.net.RootNetSetup;
import dev.openstation.installer.net.RootShell;
import dev.openstation.installer.net.shizuku.ShizukuNetwork;
import dev.openstation.installer.ota.OtaRepository;

/**
 * Drives the whole factory-reset pipeline on one worker thread:
 *
 * <ol>
 *   <li>root hotspot on the phone ({@link HotspotController});</li>
 *   <li>local DNS on the hotspot gateway plus the fake Quasar TLS server
 *       ({@link LocalDnsServer}, {@link QuasarServer}) and the iptables DNAT
 *       ({@link RootNetSetup});</li>
 *   <li>BLE provisioning so the station joins the hotspot ({@link BleProvisioner});</li>
 *   <li>wait until the station reboots into build 0921 and answers on ADB 5555;</li>
 *   <li>run the existing {@link InstallerEngine} install (root + OpenStation 2.0.3).</li>
 * </ol>
 *
 * <p>All {@link Listener} callbacks are delivered on the worker thread (or, for BLE
 * notifications, on the thread the BLE stack uses); the UI must post them to the main
 * thread itself. {@link #cancel()} is safe to call from any thread and never blocks the
 * caller: it signals the worker, interrupts it and starts a teardown thread that closes
 * servers, reverts the iptables rules and stops BLE/hotspot. Cleanup is idempotent and
 * also runs in the worker's {@code finally}, so resources are released on every path.</p>
 */
public final class SetupOrchestrator {

    public interface Listener {
        void onStage(Stage stage, String detail);

        void onLog(String line);

        void onFinished(boolean ok, String message);
    }

    public enum Stage {
        IDLE, HOTSPOT, SERVERS, BLE, WAITING_OTA, ADB, INSTALL, DONE, FAILED
    }

    /** Everything the pipeline needs. Empty {@code station*} values mirror the hotspot. */
    public static final class Config {

        /** Privileged transport to use. {@link #AUTO} prefers root, then Shizuku. */
        public enum Mode { AUTO, ROOT, SHIZUKU }

        public String wifiSsid;
        public String wifiPassword;
        public String stationSsid;
        public String stationPassword;
        public InetAddress upstreamDns;
        public Mode mode = Mode.AUTO;
    }

    private static final String TAG = "OpenStationSetup";
    static final String PREFS = "openstation-installer";

    static final String[] HIJACK_NAMES = {
            "quasar.yandex.net",
            "quasar.yandex.ru",
            "scbh.yandex.net",
            "updater.mobile.yandex.net",
            "quasar.s3.yandex.net",
            "cdnragrcyui4owdlxwfs.svc.cdn.yandex.net",
            // Passport: the station redeems the BLE x-token code at oauth.yandex.ru and
            // reads the account at login.yandex.ru. Both are answered locally so activation
            // no longer depends on a Yandex account.
            "oauth.yandex.ru",
            "login.yandex.ru",
            "mobileproxy.passport.yandex.net"
    };

    /** DNAT target for the station's port 53; the app UID cannot bind ports below 1024. */
    private static final int DNS_PORT = 5354;
    private static final int HTTP_PORT = 8080;
    private static final int HTTPS_PORT = 8443;

    private static final long BLE_JOIN_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    /**
     * How long to wait for an immediate station status after the first DNS/HTTP request
     * before treating the traffic itself as proof of the join. The 0921 BLE build does
     * not have to send 101 on network connect; without this, a long OTA download could
     * be cut by the 5-minute BLE join budget.
     */
    private static final long STATION_NETWORK_GRACE_MS = 5_000L;
    /**
     * The station keeps its setup BLE window open after a failed join, so a second
     * provisioning pass can succeed when the first one tripped on a transient (a supplicant
     * still busy from the previous attempt, a slow AP beacon). Status 2 alone cannot tell
     * those apart, so retry once before failing the run.
     */
    private static final int BLE_JOIN_ATTEMPTS = 3;
    private static final long BLE_RETRY_PAUSE_MS = 2_500L;
    private static final long OTA_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(90);
    private static final long POLL_MS = 5000L;
    private static final int SCAN_THREADS = 48;
    private static final int SCAN_CONNECT_TIMEOUT_MS = 3000;
    private static final int SCAN_AUTH_TIMEOUT_MS = 5000;
    private static final int TCP_PREFLIGHT_TIMEOUT_MS = 400;

    /**
     * Serializes start and stop of the hotspot, iptables and the local servers: a cancelled
     * run's teardown must never call stop()/revert() while a helper is still starting, and
     * a start that lost the race must never begin after the teardown cleared the fields.
     */
    private static final Object RESOURCE_LOCK = new Object();

    /** Covers BLE (5 min) + OTA wait (90 min) + install; renewed on every stage. */
    private static final long WAKE_LOCK_TIMEOUT_MS = TimeUnit.HOURS.toMillis(3);

    /** Upper bound for the worker's wait on the cancel teardown thread before finish(). */
    private static final long TEARDOWN_JOIN_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(30);

    private final Context context;
    private final SharedPreferences prefs;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final Set<String> authHinted = ConcurrentHashMap.newKeySet();

    private volatile Listener listener;
    private volatile boolean running;
    private volatile Thread worker;
    /** Helper thread started by {@link #cancel()}; the worker joins it before finish. */
    private volatile Thread teardown;
    /** Identifies the current run so a late teardown cannot stop a newer run's resources. */
    private int runGeneration;

    private volatile String apIface;
    /** DNS answer / Quasar {@code localIp}: hotspot gateway (root) or tunnel gateway. */
    private volatile String gatewayIp;
    /** Subnet to scan for the station: hotspot IPv4 in both modes. */
    private volatile String scanGateway;
    private volatile PowerManager.WakeLock wakeLock;

    private volatile HotspotController hotspot;
    private volatile LocalDnsServer dns;
    private volatile QuasarServer quasar;
    private volatile RootNetSetup rootNet;
    private volatile ShizukuNetwork shizuku;
    private volatile BleProvisioner ble;
    private volatile QuasarEndpoints endpoints;
    private volatile InstallerEngine engine;

    private volatile boolean bleJoined;
    private volatile String bleFailure;
    private final SetupReport setupReport = new SetupReport();
    /** A later generic failure does not identify which step failed. */
    private volatile String blePostJoinError;
    /** Network activity alone is not confirmation from the station. */
    private volatile boolean stationReachedNetwork;
    /** Cached 0921 station discovered early before or during BLE provisioning. */
    private volatile InstallerEngine.Station preFound0921;
    /** Suppresses listener callbacks during local self-test probes (e.g. Shizuku tunnel probe). */
    private volatile boolean ignoreStationTraffic;
    /** True when the latest BLE failure was a station status refusal (status 1..7). */
    private volatile boolean bleStationRefused;
    /**
     * Credentials shape for the next BLE pass. {@link BleProvisioner#SHAPE_AUTO} lets the
     * provisioner pick from the station's own wifiList; after a refusal the orchestrator
     * flips to the other shape so one run exercises both station code paths.
     */
    private volatile int bleShape = BleProvisioner.SHAPE_AUTO;
    private volatile CountDownLatch bleSignal;

    private volatile CountDownLatch shizukuSignal;
    private volatile String shizukuFailure;
    private volatile String shizukuIface;
    private volatile String shizukuAddress;

    public SetupOrchestrator(Context context) {
        this(context, null);
    }

    public SetupOrchestrator(Context context, Listener listener) {
        Context app = context.getApplicationContext();
        this.context = app != null ? app : context;
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.listener = listener;
    }

    /** Replaces the callback sink, e.g. after an Activity recreation. */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Validates the configuration and starts the pipeline on a new worker thread.
     *
     * @throws IllegalArgumentException when the configuration cannot work
     * @throws IllegalStateException    when a run is already in progress
     */
    public void start(Config config) {
        if (config == null) {
            throw new IllegalArgumentException("Конфигурация не задана");
        }
        final Config cfg = normalize(config);
        synchronized (this) {
            if (running) {
                throw new IllegalStateException("Установка уже выполняется");
            }
            cancelled.set(false);
            finished.set(false);
            running = true;
            bleJoined = false;
            bleFailure = null;
            blePostJoinError = null;
            stationReachedNetwork = false;
            preFound0921 = null;
            ignoreStationTraffic = false;
            bleStationRefused = false;
            bleShape = BleProvisioner.SHAPE_AUTO;
            bleSignal = new CountDownLatch(1);
            apIface = null;
            gatewayIp = null;
            scanGateway = null;
            shizukuSignal = null;
            shizukuFailure = null;
            shizukuIface = null;
            shizukuAddress = null;
            endpoints = null;
            engine = null;
            authHinted.clear();
            teardown = null;
            final int generation = ++runGeneration;
            worker = new Thread(() -> runWorker(cfg, generation), "openstation-setup");
            worker.setDaemon(true);
            worker.start();
        }
    }

    /**
     * Requests cancellation. Returns immediately; the teardown (servers, iptables, BLE,
     * hotspot) happens on a helper thread and again in the worker's {@code finally}.
     */
    public void cancel() {
        cancelled.set(true);
        InstallerEngine eng = engine;
        if (eng != null) {
            eng.cancel();
        }
        Thread thread = worker;
        if (thread != null) {
            thread.interrupt();
        }
        Thread helper = null;
        synchronized (this) {
            final int generation = runGeneration;
            Thread existing = teardown;
            if (existing == null || !existing.isAlive()) {
                helper = new Thread(() -> cleanup(generation), "openstation-teardown");
                helper.setDaemon(true);
                teardown = helper;
            }
        }
        if (helper != null) {
            helper.start();
        }
    }

    // ------------------------------------------------------------------
    // Worker
    // ------------------------------------------------------------------

    private void runWorker(Config cfg, int generation) {
        boolean ok = false;
        String message = "Отменено пользователем";
        try {
            execute(cfg);
            ok = true;
            message = "OpenStation 2.0.3 установлен";
            stage(Stage.DONE, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            message = "Отменено пользователем";
            stage(Stage.FAILED, message);
        } catch (Exception e) {
            message = cancelled.get() ? "Отменено пользователем" : InstallerEngine.brief(e);
            stage(Stage.FAILED, message);
            log("ОШИБКА: " + message);
            Log.w(TAG, "setup failed", e);
        } catch (Throwable t) {
            // An Error must still finish the run; otherwise running stays true forever.
            message = cancelled.get() ? "Отменено пользователем" : InstallerEngine.brief(t);
            stage(Stage.FAILED, message);
            log("ОШИБКА: " + message);
            Log.e(TAG, "setup failed fatally", t);
        } finally {
            cleanup(generation);
            awaitTeardown();
        }
        finish(ok, message);
    }

    private void execute(Config cfg) throws Exception {
        log("=== Автонастройка OpenStation 2.0.3 ===");
        startKeepAlive();
        checkCancelled();

        Config.Mode mode = resolveMode(cfg);
        log("Режим: " + describeMode(mode));
        if (mode == Config.Mode.SHIZUKU) {
            runShizuku(cfg);
        } else {
            runRoot(cfg);
        }

        // ---- 3. Check if 0921 station already joined (e.g. resume after ADB drop) ----
        InstallerEngine.Station station = probeConnected0921(null);
        if (station != null) {
            log("Станция " + station.ip + " уже в сети на сборке 0921 — пропускаю BLE и ожидание OTA.");
            QuasarEndpoints ep = endpoints;
            if (ep != null) {
                ep.offerOta = false;
            }
        } else {
            // ---- 3a. BLE provisioning ---------------------------------------
            stage(Stage.BLE, "BLE-настройка станции на сеть " + cfg.stationSsid + "…");
            if (!cfg.stationSsid.equals(cfg.wifiSsid)) {
                log("ВНИМАНИЕ: SSID станции «" + cfg.stationSsid
                        + "» отличается от SSID точки доступа «" + cfg.wifiSsid
                        + "». Станция должна подключаться к точке доступа телефона, иначе"
                        + " локальный Quasar-сервер ей недоступен.");
            }
            startBleProvisioning(cfg);
            waitBleJoin(cfg);

            // ---- 4. wait for the 0921 build over ADB ------------------------
            station = preFound0921;
            if (station != null) {
                QuasarEndpoints ep = endpoints;
                if (ep != null) {
                    ep.offerOta = false;
                }
                stopBle("станция уже на 0921");
            } else {
                stage(Stage.WAITING_OTA,
                        "Ожидание обновления станции до 5000000921 (до 90 минут)…");
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OTA_TIMEOUT_MS);
                station = waitForOta(deadline);
                stopBle("станция обновилась до 0921");
            }
        }

        // ---- 5. confirm the build, then install -------------------------
        stage(Stage.ADB, "Проверка ADB и сборки 0921 на " + station.ip + "…");
        long adbDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OTA_TIMEOUT_MS);
        station = confirmBuild(station, adbDeadline);

        stage(Stage.INSTALL, "Установка OpenStation 2.0.3…");
        install(station);
    }

    // ------------------------------------------------------------------
    // Mode selection
    // ------------------------------------------------------------------

    /**
     * Resolves the transport: explicit ROOT/SHIZUKU validate their prerequisite; AUTO tries
     * root first and falls back to Shizuku. Throws with user-facing Russian guidance when
     * neither is usable.
     */
    private Config.Mode resolveMode(Config cfg) throws IOException {
        Config.Mode requested = cfg.mode == null ? Config.Mode.AUTO : cfg.mode;
        if (requested == Config.Mode.ROOT) {
            if (!RootShell.available()) {
                throw new IOException("Выбран режим root, но su недоступен. Нужен root "
                        + "на телефоне или режим Shizuku (Android 13+, arm64).");
            }
            return Config.Mode.ROOT;
        }
        if (requested == Config.Mode.SHIZUKU) {
            requireShizukuPlatform();
            ShizukuNetwork network = new ShizukuNetwork(context, shizukuListener);
            if (!network.isSupported()) {
                throw new IOException("Режим Shizuku недоступен: Shizuku не запущен "
                        + "или доступ не выдан. Запустите Shizuku и разрешите доступ "
                        + "либо получите root.");
            }
            shizuku = network;
            return Config.Mode.SHIZUKU;
        }
        if (RootShell.available()) {
            return Config.Mode.ROOT;
        }
        // isSupported() alone would accept API 30-32, but startBlocking() requires 13.
        requireShizukuPlatform();
        ShizukuNetwork network = new ShizukuNetwork(context, shizukuListener);
        if (network.isSupported()) {
            shizuku = network;
            return Config.Mode.SHIZUKU;
        }
        throw new IOException("Нет ни root, ни доступного Shizuku. Нужен root (su) "
                + "или Shizuku на Android 13+ (arm64) с выданным доступом.");
    }

    /** Fails early on Android < 13, where the Shizuku transport cannot start. */
    private static void requireShizukuPlatform() throws IOException {
        if (Build.VERSION.SDK_INT < 33) {
            throw new IOException("Режим Shizuku требует Android 13 и новее (сейчас Android "
                    + Build.VERSION.RELEASE + "). Получите root или обновите систему.");
        }
    }

    private static String describeMode(Config.Mode mode) {
        return mode == Config.Mode.SHIZUKU ? "Shizuku (без root)" : "root (su)";
    }

    // ------------------------------------------------------------------
    // Root transport: hotspot + DNAT
    // ------------------------------------------------------------------

    /** Root mode, steps 1-2: hotspot, local servers and iptables DNAT. */
    private void runRoot(Config cfg) throws Exception {
        // ---- 1. hotspot -------------------------------------------------
        stage(Stage.HOTSPOT, "Запуск точки доступа " + cfg.wifiSsid + "…");
        log("Запуск точки доступа Wi-Fi «" + cfg.wifiSsid + "»…");
        HotspotController hs = new HotspotController(context);
        hotspot = hs;
        String iface;
        String gateway;
        // Serialized with cleanup(): the teardown either wins this lock (then the start
        // below sees the cancel flag and never runs) or waits and stops what did start.
        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            // Blocks until tethering is up; throws (or returns null) when it failed.
            iface = trimNull(hs.start(cfg.wifiSsid, cfg.wifiPassword));
            if (iface == null) {
                throw new IOException("Точка доступа не сообщила имя интерфейса");
            }
            gateway = trimNull(hs.gatewayIp(iface));
            if (gateway == null) {
                throw new IOException("Не удалось определить IP точки доступа (" + iface + ")");
            }
        }
        checkCancelled();
        apIface = iface;
        gatewayIp = gateway;
        scanGateway = gatewayIp;
        log("Точка доступа запущена: интерфейс " + apIface + ", IP " + gatewayIp);

        // ---- 2. DNS + Quasar + DNAT -------------------------------------
        stage(Stage.SERVERS, "Запуск DNS и Quasar-сервера…");
        InetAddress upstream = cfg.upstreamDns != null ? cfg.upstreamDns : detectUpstreamDns();
        log("DNS upstream: " + upstream.getHostAddress());

        OtaRepository ota = new OtaRepository(context);
        if (!ota.isReady()) {
            throw new IOException("Прошивка 5000000921 не готова на телефоне: "
                    + ota.file().getAbsolutePath()
                    + ". Скачайте её или импортируйте файл до запуска автонастройки.");
        }
        log("Прошивка 5000000921 готова: " + ota.length() + " Б");
        log("Вычисляю CRC32 прошивки (884 МБ)…");
        long crc = ota.crc32();
        checkCancelled();

        QuasarEndpoints ep = new QuasarEndpoints();
        ep.platform = "yandexstation_2";
        ep.otaVersion = "5000000921";
        ep.otaCrc32 = crc & 0xFFFFFFFFL;
        ep.localIp = gatewayIp;
        endpoints = ep;
        log("CRC32 прошивки: " + (crc & 0xFFFFFFFFL));

        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            dns = startDns(gatewayIp, upstream);
            QuasarServer quasarServer = new QuasarServer(
                    context, HTTPS_PORT, HTTP_PORT, ota, ep,
                    this::stationRequest);
            quasarServer.start();
            quasar = quasarServer;
        }
        checkCancelled();
        log("Quasar-сервер слушает https:" + HTTPS_PORT + " и http:" + HTTP_PORT);

        RootNetSetup net = new RootNetSetup(context);
        rootNet = net;
        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            net.apply(apIface, gatewayIp, DNS_PORT, HTTP_PORT, HTTPS_PORT);
        }
        checkCancelled();
        log("iptables DNAT применён для " + apIface + " (53→" + DNS_PORT
                + ", 80→" + HTTP_PORT + ", 443→" + HTTPS_PORT + ")");
    }

    // ------------------------------------------------------------------
    // Shizuku transport: no root, no iptables
    // ------------------------------------------------------------------

    /** Shizuku mode, steps 1-2: servers first, then the Shizuku-owned hotspot. */
    private void runShizuku(Config cfg) throws Exception {
        ShizukuNetwork network = shizuku;
        if (network == null) {
            network = new ShizukuNetwork(context, shizukuListener);
            shizuku = network;
        }

        stage(Stage.SERVERS, "Запуск DNS и Quasar-сервера…");
        InetAddress upstream = cfg.upstreamDns != null ? cfg.upstreamDns : detectUpstreamDns();
        log("DNS upstream: " + upstream.getHostAddress());

        OtaRepository ota = new OtaRepository(context);
        if (!ota.isReady()) {
            throw new IOException("Прошивка 5000000921 не готова на телефоне: "
                    + ota.file().getAbsolutePath()
                    + ". Скачайте её или импортируйте файл до запуска автонастройки.");
        }
        log("Прошивка 5000000921 готова: " + ota.length() + " Б");
        log("Вычисляю CRC32 прошивки (884 МБ)…");
        long crc = ota.crc32();
        checkCancelled();

        QuasarEndpoints ep = new QuasarEndpoints();
        ep.platform = "yandexstation_2";
        ep.otaVersion = "5000000921";
        ep.otaCrc32 = crc & 0xFFFFFFFFL;
        ep.localIp = ShizukuNetwork.TUNNEL_GATEWAY_IP;
        endpoints = ep;
        log("CRC32 прошивки: " + (crc & 0xFFFFFFFFL));

        // DNS/TLS must already be listening when the station joins the hotspot.
        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            dns = startShizukuDns(upstream);
            QuasarServer quasarServer = new QuasarServer(
                    context, HTTPS_PORT, HTTP_PORT, ota, ep,
                    this::stationRequest);
            quasarServer.start();
            quasar = quasarServer;
        }
        checkCancelled();
        log("Quasar-сервер слушает https:" + HTTPS_PORT + " и http:" + HTTP_PORT);

        stage(Stage.HOTSPOT, "Запуск точки доступа " + cfg.wifiSsid + "…");
        log("Запуск точки доступа Wi-Fi «" + cfg.wifiSsid + "» через Shizuku…");
        shizukuFailure = null;
        shizukuIface = null;
        shizukuAddress = null;
        shizukuSignal = new CountDownLatch(1);
        // Same discipline as the root branch: the teardown either wins this lock (then the
        // cancel flag below stops the start) or was queued after start() and its stop()
        // runs after startBlocking, which itself checks stopRequested. Starting outside
        // the lock let a canceled run bring the test network up after cleanup.
        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            network.start(cfg.wifiSsid, cfg.wifiPassword);
        }
        awaitShizuku();

        String iface = trimNull(shizukuIface);
        if (iface == null) {
            throw new IOException("Точка доступа Shizuku не сообщила имя интерфейса");
        }
        apIface = iface;
        gatewayIp = ShizukuNetwork.TUNNEL_GATEWAY_IP;
        String address = trimNull(shizukuAddress);
        ShizukuNetwork current = shizuku;
        if (address == null && current != null) {
            address = trimNull(current.hotspotAddress());
        }
        if (address == null) {
            throw new IOException("Не удалось определить IP точки доступа Shizuku ("
                    + apIface + ")");
        }
        scanGateway = address;
        log("Точка доступа Shizuku запущена: интерфейс " + apIface + ", IP " + scanGateway
                + ", DNS-ответ " + gatewayIp);

        // The profile is diagnostic only. The following probe checks the tunnel separately.
        readShizukuHotspot(network, cfg);
        // Never substitute a password obtained from the stored OEM configuration.
        // Self-test DNS/HTTP probes originate from this phone before BLE; keep them from
        // marking stationReachedNetwork=true or poisoning DNS/Quasar dedupe caches.
        ignoreStationTraffic = true;
        try {
            probeShizuku(network);
        } finally {
            ignoreStationTraffic = false;
            stationReachedNetwork = false;
            LocalDnsServer currentDns = dns;
            if (currentDns != null) {
                currentDns.resetNotifications();
            }
            QuasarServer currentQuasar = quasar;
            if (currentQuasar != null) {
                currentQuasar.resetNotifications();
            }
        }
    }

    /** A stored profile does not establish which settings the live hotspot applied. */
    private void readShizukuHotspot(ShizukuNetwork network, Config cfg) {
        try {
            JSONObject status = new JSONObject(network.statusJson());
            String storedSsid = status.optString("ap_ssid", "?");
            boolean ours = apReadbackMatches(cfg.wifiSsid, storedSsid);
            if (!ours) {
                log("Shizuku: сохранённый SSID отличается или неизвестен. Параметры активной точки не подтверждены.");
                return;
            }
            int security = status.optInt("ap_security", -1);
            log("Shizuku: сохранённый SSID совпадает. Это не подтверждает параметры работающей точки.");
            if (security == 0) {
                log("В сохранённом профиле указана открытая сеть. Проверьте защиту активной точки.");
            } else if (security == 2 || security == 3) {
                log("Сохранённый профиль поддерживает WPA3. Проверьте режим совместимости активной точки.");
            }
        } catch (Exception t) {
            log("Shizuku: не удалось прочитать настройки точки доступа: "
                    + InstallerEngine.brief(t));
        }
    }

    // SSID equality is a comparison only. Stored settings do not identify a live AP.
    static boolean apReadbackMatches(String requestedSsid, String storedSsid) {
        return requestedSsid != null && requestedSsid.equals(storedSsid);
    }

    /** True when a string can be a WPA2 passphrase (a readback may be redacted). */
    static boolean plausiblePassphrase(String actual) {
        return actual != null
                && actual.length() >= 8 && actual.length() <= 63
                && actual.indexOf('*') < 0 && actual.indexOf('\n') < 0;
    }

    /** Runs the shell service's end-to-end tunnel probe; stops the run if it fails. */
    private void probeShizuku(ShizukuNetwork network) throws IOException {
        log("Shizuku: проверяю туннель (DNS UDP/TCP, IPv6, HTTP 204)…");
        String result;
        try {
            result = network.probe();
        } catch (Exception e) {
            throw new IOException("Туннель Shizuku не проходит проверку: "
                    + InstallerEngine.brief(e)
                    + ". Станция не сможет подключиться к такой сети. Проверьте, что "
                    + "Shizuku работает, VPN на телефоне выключен, и повторите.", e);
        }
        try {
            JSONObject parsed = new JSONObject(result);
            log("Shizuku: туннель в порядке — DNS " + parsed.optString("udp", "?")
                    + " (UDP и TCP), HTTP " + parsed.optString("http", "?"));
        } catch (Exception e) {
            log("Shizuku: туннель проверен: " + result);
        }
    }

    /** Binds the hijacking resolver to loopback; binding failure fails the run. */
    private LocalDnsServer startShizukuDns(InetAddress upstream) throws IOException {
        Set<String> hijack = new LinkedHashSet<>(Arrays.asList(HIJACK_NAMES));
        LocalDnsServer server = new LocalDnsServer(
                ShizukuNetwork.LOCAL_DNS_ADDRESS, ShizukuNetwork.LOCAL_DNS_PORT,
                ShizukuNetwork.TUNNEL_GATEWAY_IP, hijack, upstream,
                this::stationDns);
        try {
            server.start();
        } catch (RuntimeException e) {
            throw new IOException("Не удалось занять " + ShizukuNetwork.LOCAL_DNS_ADDRESS
                    + ":" + ShizukuNetwork.LOCAL_DNS_PORT + " для DNS: "
                    + InstallerEngine.brief(e)
                    + ". Порт занят? Остановите прежний запуск/приложение-конфликт"
                    + " и повторите.", e);
        }
        log("DNS-сервер слушает " + ShizukuNetwork.LOCAL_DNS_ADDRESS + ":"
                + server.port() + ", отвечает " + ShizukuNetwork.TUNNEL_GATEWAY_IP);
        return server;
    }

    private void awaitShizuku() throws Exception {
        CountDownLatch latch = shizukuSignal;
        if (latch == null) {
            throw new IOException("Shizuku: запуск не начат");
        }
        if (!latch.await(120, TimeUnit.SECONDS)) {
            checkCancelled();
            String failure = shizukuFailure;
            throw new IOException(failure != null ? "Shizuku: " + failure
                    : "Сеть Shizuku не запустилась за 120 секунд");
        }
        checkCancelled();
        String failure = shizukuFailure;
        if (failure != null) {
            throw new IOException("Shizuku: " + failure);
        }
    }

    /**
     * Fails the run when the Shizuku transport died after startup. Without this the OTA
     * and ADB loops would keep scanning a subnet nothing routes any more for up to
     * 90 minutes.
     */
    private void checkShizukuAlive(String where) throws IOException {
        ShizukuNetwork network = shizuku;
        if (network == null) {
            return; // root mode: no Shizuku transport
        }
        String failure = shizukuFailure;
        if (failure != null) {
            throw new IOException("Сеть Shizuku отказала " + where + ": " + failure);
        }
        if (!network.isRunning()) {
            throw new IOException("Сеть Shizuku остановилась " + where
                    + ". Проверьте, что Shizuku работает и доступ выдан, и повторите.");
        }
    }

    /** ShizukuNetwork callbacks arrive on the main thread; hand them to the worker. */
    private final ShizukuNetwork.Listener shizukuListener = new ShizukuNetwork.Listener() {
        @Override
        public void onLog(String message) {
            log("Shizuku: " + message);
        }

        @Override
        public void onReady(String iface, String tunnelGateway) {
            shizukuIface = iface;
            ShizukuNetwork current = shizuku;
            shizukuAddress = current == null ? null : current.hotspotAddress();
            signalShizuku();
        }

        @Override
        public void onFailed(String message, Throwable error) {
            shizukuFailure = message == null ? "неизвестная ошибка" : message;
            signalShizuku();
        }
    };

    private void signalShizuku() {
        CountDownLatch latch = shizukuSignal;
        if (latch != null) {
            latch.countDown();
        }
    }

    // ------------------------------------------------------------------
    // BLE
    // ------------------------------------------------------------------

    private final BleProvisioningListener bleListener = new BleProvisioningListener() {
        @Override
        public void onLog(String line) {
            log("BLE: " + line);
        }

        @Override
        public void onStatus(int statusCode, String name) {
            setupReport.record(statusCode);
            log("BLE статус " + statusCode + " (" + name + ")");
            if (SetupStatus.isError(statusCode)) {
                bleStationRefused = true;
                bleFailure = "станция сообщила " + name + " (" + statusCode + ")";
                if (bleJoined || stationReachedNetwork) {
                    blePostJoinError = setupReport.failure(statusCode);
                    log("BLE: " + blePostJoinError);
                }
                signalBle();
            } else if (SetupStatus.isTerminalSuccess(statusCode)) {
                bleJoined = true;
                signalBle();
            }
        }

        @Override
        public void onProvisioned(String ssid) {
            log("BLE: станция подключилась к сети " + ssid);
            bleJoined = true;
            signalBle();
        }

        @Override
        public void onError(String message, Throwable t) {
            log("BLE ошибка: " + message + (t == null ? "" : " (" + t + ")"));
            bleFailure = message;
            signalBle();
        }
    };

    private void signalBle() {
        CountDownLatch latch = bleSignal;
        if (latch != null) {
            latch.countDown();
        }
    }

    /** Starts one BLE provisioning pass with the run's credentials. */
    private void startBleProvisioning(Config cfg) throws Exception {
        setupReport.reset();
        int shape = bleShape;
        log("BLE: передаю станции Wi-Fi «" + cfg.stationSsid + "»"
                + (shape == BleProvisioner.SHAPE_UNKNOWN ? " (UNKNOWN+hash)"
                : shape == BleProvisioner.SHAPE_WPA ? " (WPA+SSID)"
                : " (форма по видимости SSID в wifiList станции)") + "…");
        BleProvisioner provisioner = new BleProvisioner(context, bleListener);
        synchronized (RESOURCE_LOCK) {
            checkCancelled();
            ble = provisioner;
            provisioner.start(cfg.stationSsid, cfg.stationPassword, "", shape);
        }
    }

    /**
     * Drops the failed provisioning session and starts a fresh one after a short pause. The
     * station keeps its setup window open after a failed join, so this is safe; the pause
     * lets the old GATT callbacks drain before the failure flags are cleared.
     */
    private void restartBleAfterRefusal(Config cfg) throws Exception {
        stopBle("повтор после отказа станции");
        sleep(BLE_RETRY_PAUSE_MS);
        checkCancelled();
        synchronized (this) {
            bleFailure = null;
            bleJoined = false;
            blePostJoinError = null;
            bleStationRefused = false;
            bleSignal = new CountDownLatch(1);
        }
        startBleProvisioning(cfg);
    }

    /** Journal sink for the Quasar server; also marks that the station reached the network. */
    private void stationRequest(String line) {
        if (ignoreStationTraffic) {
            return;
        }
        stationReachedNetwork = true;
        log("Станция: " + line);
    }

    /** Journal sink for the local resolver; same network-reached signal as HTTP(S). */
    private void stationDns(String name, int type) {
        if (ignoreStationTraffic) {
            return;
        }
        stationReachedNetwork = true;
        log("Станция: DNS " + name + " (тип " + type + ")");
    }

    private void waitBleJoin(Config cfg) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BLE_JOIN_TIMEOUT_MS);
        long nextNeighbours = 0L;
        String lastNeighbours = "";
        boolean neighbourSampled = false;
        ShizukuNetwork network = shizuku;
        long[] tunnelBase = tunnelCounters(network);
        long[] apBase = apCounters(network);
        long lastOut = Long.MIN_VALUE;
        long lastIn = Long.MIN_VALUE;
        long networkReachedAt = 0L;
        int attempt = 1;
        while (true) {
            checkCancelled();
            checkShizukuAlive("во время BLE-настройки");
            String failure = bleFailure;
            if (failure != null) {
                logBleJoinDiagnostics(network, cfg, tunnelBase, apBase);
                InstallerEngine.Station existing = probeConnected0921(lastNeighbours);
                if (existing == null && !bleStationRefused && stationReachedNetwork) {
                    InstallerEngine.Station scanned = scanOnce();
                    if (scanned != null && isBuild0921(scanned)) {
                        existing = scanned;
                    }
                }
                if (existing != null) {
                    preFound0921 = existing;
                    log("BLE завершился (" + failure + "), но станция " + existing.ip
                            + " уже на сборке 0921 — продолжаю установку.");
                    return;
                }
                if (bleJoined) {
                    log("BLE завершился после подтверждения Wi-Fi (" + failure
                            + ") — перехожу к ожиданию 0921.");
                    return;
                }
                if (!bleStationRefused && stationReachedNetwork) {
                    log("BLE: сессия прервалась (" + failure + "), но станция уже выходит"
                            + " в сеть — перехожу к ожиданию 0921.");
                    return;
                }
                String postJoin = blePostJoinError;
                if (postJoin != null) {
                    throw new IOException(postJoin);
                }
                // A station refusal leaves Wi-Fi on and scanned, so the next pass starts
                // warm; a dead GATT session (status 62/8, stalled queue) is usually
                // transient. Retry both only while the 5-minute budget can still start
                // a pass; a refusal must not bypass the deadline (gate 21: it did, and
                // the run could stay alive for three 5-minute passes).
                long left = deadline - System.nanoTime();
                boolean retryable = attempt < BLE_JOIN_ATTEMPTS
                        && left > TimeUnit.SECONDS.toNanos(45);
                if (retryable) {
                    attempt++;
                    BleProvisioner current = ble;
                    int lastShape = current == null
                            ? BleProvisioner.SHAPE_AUTO : current.lastCredentialShape();
                    Boolean seen = null;
                    Boolean secureSeen = null;
                    if (current != null) {
                        try {
                            seen = current.stationSeesSsid();
                            secureSeen = current.stationSsidSecure();
                        } catch (RuntimeException ignored) {
                            // the provisioner is being torn down
                        }
                    }
                    // The hash path needs the SSID in the station's own scan AND a scan
                    // entry the station did not classify as open (an OPEN entry would build
                    // an OPEN config that cannot join our WPA2 AP — the same rule AUTO
                    // applies). Without both, repeating UNKNOWN wastes a pass, so keep the
                    // typed record instead of flipping.
                    boolean hashPossible = StationWifiList.preferHashPath(
                            Boolean.TRUE.equals(seen), secureSeen);
                    bleShape = lastShape == BleProvisioner.SHAPE_UNKNOWN
                            ? BleProvisioner.SHAPE_WPA
                            : lastShape == BleProvisioner.SHAPE_WPA
                            ? (hashPossible
                                    ? BleProvisioner.SHAPE_UNKNOWN
                                    : BleProvisioner.SHAPE_WPA)
                            : BleProvisioner.SHAPE_AUTO;
                    log("BLE: " + (bleStationRefused
                            ? "станция не подключилась к Wi-Fi (" + failure + ")"
                            : "сессия прервалась (" + failure + ")")
                            + "; повторяю BLE-настройку, попытка " + attempt + "/"
                            + BLE_JOIN_ATTEMPTS
                            + (bleShape == BleProvisioner.SHAPE_UNKNOWN
                            ? " с формой UNKNOWN+hash"
                            : bleShape == BleProvisioner.SHAPE_WPA
                            ? " с формой WPA+SSID" : "")
                            + (!hashPossible && bleShape == BleProvisioner.SHAPE_WPA
                            ? " (станция не видела SSID или считает точку открытой —"
                                    + " hash-путь не сработает, "
                                    + (lastShape == BleProvisioner.SHAPE_WPA
                                    ? "остаюсь на WPA+SSID" : "перехожу на WPA+SSID")
                                    + ")"
                            : ""));
                    restartBleAfterRefusal(cfg);
                    long[] fresh = tunnelCounters(network);
                    if (fresh != null) {
                        tunnelBase = fresh;
                        lastOut = Long.MIN_VALUE;
                        lastIn = Long.MIN_VALUE;
                    }
                    apBase = apCounters(network);
                    continue;
                }
                throw new IOException("BLE: " + failure);
            }
            if (bleJoined) {
                log("BLE: станция подтвердила подключение к Wi-Fi");
                logTunnelTotals(network, tunnelBase);
                return;
            }
            if (stationReachedNetwork) {
                long now = System.nanoTime();
                if (networkReachedAt == 0L) {
                    networkReachedAt = now;
                } else if (now - networkReachedAt
                        >= TimeUnit.MILLISECONDS.toNanos(STATION_NETWORK_GRACE_MS)) {
                    log("BLE: станция уже в сети (DNS/HTTP) — подтверждаю подключение"
                            + " по трафику");
                    BleProvisioner current = ble;
                    if (current != null) {
                        current.confirmJoined();
                    }
                    logTunnelTotals(network, tunnelBase);
                    return;
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                logBleJoinDiagnostics(network, cfg, tunnelBase, apBase);
                throw new IOException("Станция не подтвердила подключение к Wi-Fi за 5 минут."
                        + " Проверьте SSID/пароль точки доступа и близость станции.");
            }
            CountDownLatch latch = bleSignal;
            if (latch != null) {
                if (latch.await(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)),
                        TimeUnit.NANOSECONDS)) {
                    continue;
                }
            } else {
                sleep(Math.min(TimeUnit.NANOSECONDS.toMillis(remaining), 1000L));
            }
            // The neighbour table tells association + DHCP apart from "never seen the AP":
            // a station MAC with a lladdr means it joined and leased an address, so a
            // subsequent status 2 is a post-join validation failure, not an RF/credential
            // one. The TUN counters do the same for "the station never sent a single
            // packet". Poll every 5 s; log changes, plus the first sample even when empty
            // (an empty table must not be indistinguishable from a failed poll).
            if (System.nanoTime() >= nextNeighbours) {
                nextNeighbours = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                if (network != null && network.isRunning()) {
                    try {
                        String table = network.neighbors();
                        if (!neighbourSampled || !table.equals(lastNeighbours)) {
                            neighbourSampled = true;
                            lastNeighbours = table;
                            String text = table.trim().replace('\n', ' ');
                            log(text.isEmpty()
                                    ? "Shizuku: на точке доступа пока нет соседей"
                                    : "Shizuku: соседи на точке доступа — " + text);
                        }
                    } catch (Exception t) {
                        log("Shizuku: не удалось прочитать соседей: "
                                + InstallerEngine.brief(t));
                    }
                    long[] now = tunnelCounters(network);
                    if (now != null && tunnelBase != null) {
                        long out = now[0] - tunnelBase[0];
                        long in = now[1] - tunnelBase[1];
                        if (out != lastOut || in != lastIn) {
                            lastOut = out;
                            lastIn = in;
                            // These are the bridge's own counters: client→engine traffic
                            // includes the phone's apps as well as a forwarded station,
                            // so the line must not attribute it to the station (gate 27:
                            // a run that never associated still showed "от станции 19").
                            log("Shizuku: туннель — клиент→движок " + out
                                    + " пакетов, движок→клиент " + in + " пакетов");
                        }
                    }
                }
                if (stationReachedNetwork || !lastNeighbours.trim().isEmpty()
                        || !prefs.getString("last_ip", "").isEmpty()) {
                    InstallerEngine.Station early0921 = probeConnected0921(lastNeighbours);
                    if (early0921 != null) {
                        preFound0921 = early0921;
                        log("Станция " + early0921.ip + " уже в сети на сборке 0921"
                                + " — завершаю ожидание BLE.");
                        return;
                    }
                }
            }
        }
    }

    /** App-side TUN counters, or null when the Shizuku tunnel is not up. */
    private long[] tunnelCounters(ShizukuNetwork network) {
        if (network == null) {
            return null;
        }
        try {
            return network.tunnelStats();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Logs how much traffic crossed the app-side tunnel bridge since the baseline. These are
     * bridge directions, not station attribution: client→engine traffic also contains the
     * phone's own packets (DNS, probes), which is why a run that never associated can still
     * show a growing count (gate 27).
     */
    private void logTunnelTotals(ShizukuNetwork network, long[] base) {
        long[] now = tunnelCounters(network);
        if (now == null || base == null) {
            return;
        }
        log("Shizuku: в туннеле клиент→движок " + (now[0] - base[0])
                + " пакетов (" + (now[2] - base[2]) + " байт), движок→клиент "
                + (now[1] - base[1]) + " пакетов (" + (now[3] - base[3]) + " байт)");
    }

    /**
     * On a failed join, dumps what only the phone side knows: whether any packet from the
     * station ever crossed the tunnel, what the AP interface counters say, and the hostapd /
     * wpa_supplicant association lines. The BLE status collapses every cause into status 2,
     * so this is the only way to tell "never associated" from "bad password".
     */
    private void logBleJoinDiagnostics(ShizukuNetwork network, Config cfg, long[] base,
                                       long[] apBase) {
        if (network == null || !network.isRunning()) {
            return;
        }
        logTunnelTotals(network, base);
        if (cfg != null) {
            readShizukuHotspot(network, cfg);
        }
        try {
            JSONObject telemetry = new JSONObject(network.apTelemetry());
            log("Shizuku: точка доступа " + telemetry.optString("iface", "?")
                    + " — rx " + telemetry.optString("ap_rx_packets", "?")
                    + " / tx " + telemetry.optString("ap_tx_packets", "?")
                    + " пакетов, ошибки rx/tx " + telemetry.optString("ap_rx_errors", "?")
                    + "/" + telemetry.optString("ap_tx_errors", "?"));
            logApVerdict(network, telemetry, base, apBase);
            logSection("ip -s link", telemetry.optString("link", ""));
            logSection("соседи IPv4", telemetry.optString("neigh4", ""));
            logSection("соседи IPv6", telemetry.optString("neigh6", ""));
            logSection("dumpsys wifi", telemetry.optString("wifi", ""));
            logSection("dumpsys tethering", telemetry.optString("tethering", ""));
            logSection("logcat hostapd/wpa", telemetry.optString("log", ""));
        } catch (Exception t) {
            log("Shizuku: диагностика точки доступа недоступна: "
                    + InstallerEngine.brief(t));
        }
    }

    /**
     * Turns the counters into one conclusion, because the BLE status collapses every cause
     * into status 2 and the hardware log is read by a human afterwards. The rx delta is the
     * decisive number: probe requests alone raise it, so "frames arrived but no client"
     * separates "the station never saw/probed the AP" from "it saw it and did not finish
     * associating" (auth, security, deauth) — and those need opposite fixes.
     */
    private void logApVerdict(ShizukuNetwork network, JSONObject telemetry,
                              long[] tunnelBase, long[] apBase) {
        long rx = parseCounter(telemetry.optString("ap_rx_packets", ""));
        int clients = -1;
        String ids = "";
        try {
            JSONObject status = new JSONObject(network.statusJson());
            clients = status.optInt("clients", -1);
            ids = status.optString("client_ids", "");
        } catch (Exception ignored) {
            // status is a second binder call; the counters alone still give a verdict
        }
        // Bridge traffic count for the verdict line; NOT proof the station joined — the
        // phone's own DNS/probe packets travel the same client→engine direction.
        long tunnelOut = -1;
        long[] now = tunnelCounters(network);
        if (now != null && tunnelBase != null) {
            tunnelOut = now[0] - tunnelBase[0];
        }
        Boolean sees = null;
        Boolean secure = null;
        BleProvisioner provisioner = ble;
        if (provisioner != null) {
            try {
                sees = provisioner.stationSeesSsid();
                secure = provisioner.stationSsidSecure();
            } catch (RuntimeException ignored) {
                // the provisioner may already be tearing down
            }
        }
        int shape = bleShape;
        long latency = -1L;
        BleProvisioner currentProvisioner = ble;
        if (currentProvisioner != null) {
            int last = currentProvisioner.lastCredentialShape();
            if (last == BleProvisioner.SHAPE_WPA || last == BleProvisioner.SHAPE_UNKNOWN) {
                shape = last;
            }
            try {
                latency = currentProvisioner.lastStatusLatencyMs();
            } catch (RuntimeException ignored) {
                // tearing down
            }
        }
        // <2 s means the station rejected the record before associating (hash-path miss),
        // ~20–30 s means it actually tried to associate and timed out.
        String timing = latency < 0L ? ""
                : ", статус через " + latency + " мс"
                        + (latency < 2_000L ? " (отказ до ассоциации)"
                        : latency > 15_000L ? " (похоже на таймаут ассоциации)" : "");
        String link = (clients >= 0 ? "клиентов " + clients : "клиентов ?")
                + (ids.isEmpty() ? "" : " [" + ids + "]")
                + ", в туннеле клиент→движок "
                + (tunnelOut >= 0 ? tunnelOut + " пакетов" : "? пакетов")
                + ", станция видит SSID: " + (sees == null ? "?" : sees ? "да" : "НЕТ")
                + (Boolean.TRUE.equals(secure) ? " (secure=true)"
                : Boolean.FALSE.equals(secure) ? " (secure=false — её scan считает точку"
                        + " открытой)" : "")
                + ", форма: " + (shape == BleProvisioner.SHAPE_UNKNOWN ? "UNKNOWN+hash"
                : shape == BleProvisioner.SHAPE_WPA ? "WPA+SSID" : "выбиралась по wifiList")
                + timing;
        if (rx < 0 || apBase == null) {
            log("Shizuku: вердикт неполный — счётчики AP недоступны (" + link + ")");
            return;
        }
        long delta = rx - apBase[0];
        String hostapd = telemetry.optString("log", "")
                .toLowerCase(java.util.Locale.ROOT);
        boolean staConnected = hostapd.contains("ap-sta-connected")
                || hostapd.contains("ap_sta_connected");
        boolean deauth = hostapd.contains("deauthenticated")
                || hostapd.contains("disassociated");
        // Only a tethering client or traffic actually observed from the station (DNS/HTTP
        // reaching our servers, counted after the probe) proves the station reached the
        // network. The bridge counter alone does not: it also counts the phone's packets.
        if (clients > 0 || stationReachedNetwork) {
            log("Shizuku: вердикт — станция дошла до сети (" + link + "): отказ выше"
                    + " ассоциации, смотрите проверку станции после подключения");
        } else if (delta > 0 && staConnected) {
            log("Shizuku: вердикт — hostapd видел ассоциацию станции, но клиента уже нет"
                    + " (" + link + (deauth ? ", есть deauth" : "") + "): станцию выбило"
                    + " после подключения — смотрите причину в logcat hostapd");
        } else if (delta > 0) {
            log("Shizuku: вердикт — AP принял " + delta + " кадров от станции, но клиент"
                    + " не подключён (" + link + "): станция видела точку и пробовала,"
                    + " ассоциация не завершилась — смотрите deauth reason в hostapd");
        } else if (Boolean.FALSE.equals(sees)) {
            log("Shizuku: вердикт — точка не приняла от станции ни одного кадра (" + link
                    + "), и станция сама не видит «OpenStation» в своём сканировании:"
                    + " причина на радиоуровне (band/channel/мощность), пароль ни при чём");
        } else {
            log("Shizuku: вердикт — точка не приняла от станции ни одного кадра (" + link
                    + "): станция не пробовала подключиться к «OpenStation» — проблема"
                    + " видимости (band/channel), а не пароля");
        }
    }

    /** AP sysfs rx/tx packet counters, or null when the service cannot read them. */
    private long[] apCounters(ShizukuNetwork network) {
        if (network == null) {
            return null;
        }
        try {
            JSONObject status = new JSONObject(network.statusJson());
            long rx = parseCounter(status.optString("ap_rx_packets", ""));
            long tx = parseCounter(status.optString("ap_tx_packets", ""));
            if (rx < 0 || tx < 0) {
                return null;
            }
            return new long[]{rx, tx};
        } catch (Exception e) {
            return null;
        }
    }

    /** Parses a sysfs counter; -1 means the service returned an empty/unknown value. */
    private static long parseCounter(String text) {
        if (text == null) {
            return -1L;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Logs one multi-line diagnostic section, bounded so the journal stays readable. */
    private void logSection(String title, String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        if (trimmed.length() > 3000) {
            trimmed = trimmed.substring(0, 3000) + "…";
        }
        log("Shizuku: " + title + " —\n" + trimmed);
    }

    private void stopBle(String reason) {
        BleProvisioner provisioner;
        synchronized (this) {
            provisioner = ble;
            ble = null;
        }
        if (provisioner != null) {
            try {
                provisioner.stop();
                log("BLE остановлен (" + reason + ")");
            } catch (RuntimeException e) {
                log("BLE stop: " + InstallerEngine.brief(e));
            }
        }
    }

    // ------------------------------------------------------------------
    // Station discovery / OTA wait
    // ------------------------------------------------------------------

    private InstallerEngine.Station waitForOta(long deadline) throws Exception {
        engine(); // fail now, not silently in every scan task, when the ADB key cannot load
        String lastDescribe = "";
        while (true) {
            checkCancelled();
            QuasarServer quasarNow = quasar;
            if (quasarNow != null && quasarNow.certificateRejected()) {
                String advice = QuasarServer.certificateRejectionAdvice();
                throw new IOException(Character.toUpperCase(advice.charAt(0))
                        + advice.substring(1));
            }
            String postJoin = blePostJoinError;
            if (postJoin != null) {
                throw new IOException(postJoin);
            }
            checkShizukuAlive("во время ожидания обновления");
            InstallerEngine.Station station = scanOnce();
            if (station != null) {
                if (isBuild0921(station)) {
                    log("Станция на сборке 0921: " + station.ip + " (" + station.describe() + ")");
                    QuasarEndpoints ep = endpoints;
                    if (ep != null) {
                        ep.offerOta = false;
                        log("921 установлена, offerOta=false — станция больше не увидит"
                                + " обновление, ждём ADB.");
                    }
                    return station;
                }
                String describe = station.describe();
                if (!describe.equals(lastDescribe)) {
                    lastDescribe = describe;
                    log("Станция " + station.ip + " отвечает, но сборка ещё не 0921: "
                            + describe + " — продолжаю ждать обновления.");
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("Станция не перешла на сборку 0921 за 90 минут."
                        + " Проверьте журнал Quasar-сервера на телефоне и повторите"
                        + " (прошивка 884 МБ идёт по Wi-Fi долго).");
            }
            sleep(Math.min(POLL_MS, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }
    }

    /** One pass over the hotspot subnet; returns the first Station Max that answers ADB. */
    private InstallerEngine.Station scanOnce() throws Exception {
        List<String> hosts = scanCandidates();
        if (hosts.isEmpty()) {
            return null;
        }
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(SCAN_THREADS, hosts.size()));
        try {
            List<Future<InstallerEngine.Station>> futures = new ArrayList<>(hosts.size());
            for (final String host : hosts) {
                futures.add(pool.submit((Callable<InstallerEngine.Station>)
                        () -> probeCandidate(host)));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            for (Future<InstallerEngine.Station> future : futures) {
                checkCancelled();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    InstallerEngine.Station station = future.get(remaining, TimeUnit.NANOSECONDS);
                    if (station != null) {
                        return station;
                    }
                } catch (TimeoutException e) {
                    break;
                } catch (ExecutionException e) {
                    // No ADB on that host: normal for almost every address in the /24.
                }
            }
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    private InstallerEngine.Station probeCandidate(String host) {
        if (cancelled.get()) {
            return null;
        }
        if (!portOpen(host, InstallerEngine.PORT, TCP_PREFLIGHT_TIMEOUT_MS)) {
            return null;
        }
        try {
            InstallerEngine.Station station = engine().connectAndProbe(
                    host, SCAN_CONNECT_TIMEOUT_MS, SCAN_AUTH_TIMEOUT_MS,
                    InstallerEngine.QUIET);
            if (station != null && station.looksLikeMax()) {
                prefs.edit().putString("last_ip", station.ip).apply();
                return station;
            }
            return null;
        } catch (Exception e) {
            if (authHinted.add(host)) {
                log(host + ": ADB-порт 5555 открыт, но probe не прошёл — вероятно, станция"
                        + " ждёт подтверждения ключа. Подтвердите запрос отладки на ТВ.");
            }
            return null;
        }
    }

    private InstallerEngine.Station probeConnected0921(String neighborTable) {
        if (cancelled.get()) {
            return null;
        }
        String table = neighborTable;
        if (table == null) {
            ShizukuNetwork net = shizuku;
            if (net != null && net.isRunning()) {
                try {
                    table = net.neighbors();
                } catch (Exception ignored) {
                }
            }
        }
        Set<String> candidates = new LinkedHashSet<>();
        String saved = prefs.getString("last_ip", "");
        if (saved != null && !saved.trim().isEmpty()) {
            candidates.add(saved.trim());
        }
        candidates.addAll(extractNeighborIps(table, scanGateway));
        for (String host : candidates) {
            if (cancelled.get()) {
                return null;
            }
            InstallerEngine.Station station = probeCandidate(host);
            if (station != null && isBuild0921(station)) {
                return station;
            }
        }
        return null;
    }

    static List<String> extractNeighborIps(String table, String excludeIp) {
        List<String> out = new ArrayList<>();
        if (table == null || table.isEmpty()) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : table.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] tokens = line.split("\\s+");
            if (tokens.length == 0) {
                continue;
            }
            String ip = tokens[0].trim();
            if (!ip.matches("\\d{1,3}(\\.\\d{1,3}){3}") || ip.equals(excludeIp)) {
                continue;
            }
            String upper = line.toUpperCase(java.util.Locale.ROOT);
            if (!upper.contains("LLADDR") && (upper.contains("FAILED") || upper.contains("INCOMPLETE"))) {
                continue;
            }
            if (seen.add(ip)) {
                out.add(ip);
            }
        }
        return out;
    }

    private List<String> scanCandidates() {
        Set<String> hosts = new LinkedHashSet<>();
        String saved = prefs.getString("last_ip", "");
        if (saved != null && !saved.trim().isEmpty()) {
            hosts.add(saved.trim());
        }
        String gateway = scanGateway;
        if (gateway != null && gateway.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            String prefix = gateway.substring(0, gateway.lastIndexOf('.') + 1);
            for (int i = 1; i <= 254; i++) {
                String host = prefix + i;
                if (!host.equals(gateway)) {
                    hosts.add(host);
                }
            }
        }
        return new ArrayList<>(hosts);
    }

    private static boolean portOpen(String host, int port, int timeoutMs) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Nothing to do: the probe only needed the connection result.
            }
        }
    }

    private static boolean isBuild0921(InstallerEngine.Station station) {
        return InstallerEngine.BUILD_0921.equals(station.prop("AB_BUILD_ID"))
                || InstallerEngine.BUILD_0921.equals(station.prop("AB_DISPLAY_ID"));
    }

    /** Re-probes the station until ADB confirms build 0921; never installs on an old build. */
    private InstallerEngine.Station confirmBuild(InstallerEngine.Station station, long deadline)
            throws Exception {
        engine();
        String ip = station.ip;
        while (true) {
            checkCancelled();
            checkShizukuAlive("во время проверки ADB");
            InstallerEngine.Station probed;
            try {
                probed = engine().connectAndProbe(ip, 8000, 30_000);
            } catch (Exception e) {
                log("ADB: " + ip + " пока не отвечает: " + InstallerEngine.brief(e));
                probed = null;
            }
            if (probed != null) {
                if (isBuild0921(probed)) {
                    log("ADB: сборка 0921 подтверждена (" + probed.describe() + ")");
                    return probed;
                }
                ip = probed.ip;
                log("ADB: на " + ip + " сборка " + probed.prop("AB_BUILD_ID")
                        + "/" + probed.prop("AB_DISPLAY_ID")
                        + " — установка на старую сборку запрещена, продолжаю ждать.");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("Станция не подтвердила сборку 0921 по ADB за отведённое"
                        + " время — установка остановлена.");
            }
            sleep(Math.min(POLL_MS, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }
    }

    // ------------------------------------------------------------------
    // Install
    // ------------------------------------------------------------------

    private void install(InstallerEngine.Station station) throws Exception {
        checkCancelled();
        InstallerEngine installer = new InstallerEngine(context, this::log);
        synchronized (this) {
            engine = installer;
        }
        // Close the cancel window between confirmBuild() and publishing this engine.
        if (cancelled.get()) {
            installer.cancel();
        }
        checkCancelled();
        final int[] lastPercent = {-1};
        installer.install(station, (percent, stageName) -> {
            if (percent == lastPercent[0]) {
                return;
            }
            lastPercent[0] = percent;
            stage(Stage.INSTALL, stageName + " (" + percent + "%)");
        });
    }

    // ------------------------------------------------------------------
    // Networking helpers
    // ------------------------------------------------------------------

    /**
     * Binds the hijacking resolver to the hotspot gateway. The DNAT targets that exact
     * address, so a wildcard fallback could never help — and would expose the resolver to
     * the upstream LAN. Binding failure fails the run.
     */
    private LocalDnsServer startDns(String answerIp, InetAddress upstream) throws IOException {
        Set<String> hijack = new LinkedHashSet<>(Arrays.asList(HIJACK_NAMES));
        LocalDnsServer server = new LocalDnsServer(answerIp, DNS_PORT, answerIp, hijack, upstream,
                this::stationDns);
        try {
            server.start();
        } catch (RuntimeException e) {
            throw new IOException("Не удалось занять " + answerIp + ":" + DNS_PORT
                    + " для DNS: " + InstallerEngine.brief(e)
                    + ". Порт занят? Остановите прежний запуск/приложение-конфликт"
                    + " и повторите.", e);
        }
        log("DNS-сервер слушает " + answerIp + ":" + server.port());
        return server;
    }

    private InetAddress detectUpstreamDns() {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(
                    Context.CONNECTIVITY_SERVICE);
            if (manager != null) {
                Network network = manager.getActiveNetwork();
                LinkProperties properties = network == null
                        ? null : manager.getLinkProperties(network);
                if (properties != null) {
                    InetAddress fallback = null;
                    for (InetAddress address : properties.getDnsServers()) {
                        if (address == null) {
                            continue;
                        }
                        if (address instanceof Inet4Address) {
                            return address;
                        }
                        if (fallback == null) {
                            fallback = address;
                        }
                    }
                    if (fallback != null) {
                        return fallback;
                    }
                }
            }
        } catch (Exception e) {
            log("Не удалось определить DNS активной сети: " + InstallerEngine.brief(e));
        }
        try {
            return InetAddress.getByName("1.1.1.1");
        } catch (Exception e) {
            throw new IllegalStateException("Нет доступного upstream DNS", e);
        }
    }

    // ------------------------------------------------------------------
    // Cleanup
    // ------------------------------------------------------------------

    /**
     * Idempotent, null-safe teardown of everything the run may have started. Does nothing
     * when {@code generation} is no longer the current run: a late teardown thread from a
     * cancelled run must never stop a newer run's hotspot or servers.
     */
    private void cleanup(int generation) {
        // cancel() interrupts the worker, and RootShell.run on an interrupted thread kills
        // its child immediately and returns "Interrupted" — every su teardown below would
        // be a silent no-op. Clear the flag first so revert/stop actually execute, and the
        // log then shows their real results.
        Thread.interrupted();

        synchronized (this) {
            if (generation != runGeneration) {
                return;
            }
        }

        // Start and stop share one lock: when this teardown wins it, the worker's next
        // start sees the cancel flag and never runs; when the worker already started, the
        // teardown waits here and then stops exactly what is running. The fields are
        // cleared in the same critical section and only after the stop calls, so no other
        // thread can observe them null while the resource is still alive.
        synchronized (RESOURCE_LOCK) {
            RootNetSetup net;
            BleProvisioner provisioner;
            QuasarServer quasarServer;
            LocalDnsServer dnsServer;
            HotspotController hs;
            ShizukuNetwork shizukuNetwork;
            synchronized (this) {
                if (generation != runGeneration) {
                    return;
                }
                net = rootNet;
                provisioner = ble;
                quasarServer = quasar;
                dnsServer = dns;
                hs = hotspot;
                shizukuNetwork = shizuku;
                engine = null;
            }
            if (net != null) {
                try {
                    net.revert();
                    log("iptables: правила DNAT/INPUT/V6 сняты");
                } catch (Exception e) {
                    log("iptables revert: " + InstallerEngine.brief(e));
                }
            }
            if (quasarServer != null) {
                try {
                    quasarServer.close();
                } catch (RuntimeException e) {
                    log("Quasar close: " + InstallerEngine.brief(e));
                }
            }
            if (dnsServer != null) {
                try {
                    dnsServer.close();
                } catch (RuntimeException e) {
                    log("DNS close: " + InstallerEngine.brief(e));
                }
            }
            if (hs != null) {
                try {
                    hs.stop();
                    log("Точка доступа остановлена");
                } catch (RuntimeException e) {
                    log("Hotspot stop: " + InstallerEngine.brief(e));
                }
            }
            if (provisioner != null) {
                try {
                    provisioner.stop();
                } catch (RuntimeException e) {
                    log("BLE stop: " + InstallerEngine.brief(e));
                }
            }
            if (shizukuNetwork != null) {
                try {
                    shizukuNetwork.stop();
                    if (shizukuNetwork.awaitStopped(90, TimeUnit.SECONDS)) {
                        log("Сеть Shizuku остановлена");
                    } else {
                        log("Сеть Shizuku: остановка не завершилась за 90 с — продолжаю");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log("Сеть Shizuku: ожидание остановки прервано");
                } catch (RuntimeException e) {
                    log("Shizuku stop: " + InstallerEngine.brief(e));
                }
            }
            synchronized (this) {
                if (generation == runGeneration) {
                    if (rootNet == net) {
                        rootNet = null;
                    }
                    if (ble == provisioner) {
                        ble = null;
                    }
                    if (quasar == quasarServer) {
                        quasar = null;
                    }
                    if (dns == dnsServer) {
                        dns = null;
                    }
                    if (hotspot == hs) {
                        hotspot = null;
                    }
                    if (shizuku == shizukuNetwork) {
                        shizuku = null;
                    }
                }
            }
        }

        boolean current;
        synchronized (this) {
            current = generation == runGeneration;
        }
        if (current) {
            try {
                KeepAliveService.release(context, KeepAliveService.OWNER_SETUP);
            } catch (RuntimeException e) {
                log("KeepAlive release: " + InstallerEngine.brief(e));
            }
        }

        // Released last: the serialized cleanup above can wait up to the hotspot start
        // (45 s) or the revert/stop timeouts, and the CPU must not sleep in that window.
        // Keeping the field set until here also lets renewWakeLock() extend it while a
        // pending stage is still reporting.
        PowerManager.WakeLock lock = null;
        synchronized (this) {
            if (generation == runGeneration) {
                lock = wakeLock;
                wakeLock = null;
            }
        }
        if (lock != null) {
            try {
                if (lock.isHeld()) {
                    lock.release();
                    log("PARTIAL_WAKE_LOCK отпущен");
                }
            } catch (RuntimeException e) {
                log("WakeLock release: " + InstallerEngine.brief(e));
            }
        }
    }

    /**
     * Bounded wait for the cancel teardown thread, so {@link #finish(boolean, String)}
     * reports only after the resources are actually released. Thirty seconds cover the
     * su stop/revert timeouts; a longer teardown is logged and stops blocking the report.
     */
    private void awaitTeardown() {
        Thread thread;
        synchronized (this) {
            thread = teardown;
        }
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(TEARDOWN_JOIN_TIMEOUT_MS);
        boolean interrupted = false;
        while (thread.isAlive()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                log("Уборка не завершилась за 30 секунд — отчёт без ожидания");
                break;
            }
            try {
                thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Foreground service + PARTIAL_WAKE_LOCK so the hotspot/OTA survive a sleeping CPU. */
    private void startKeepAlive() {
        try {
            KeepAliveService.acquire(context, KeepAliveService.OWNER_SETUP);
        } catch (RuntimeException e) {
            log("KeepAlive: " + InstallerEngine.brief(e));
        }
        try {
            PowerManager manager = (PowerManager) context.getSystemService(
                    Context.POWER_SERVICE);
            if (manager == null) {
                log("PowerManager недоступен — работаю без WakeLock");
                return;
            }
            PowerManager.WakeLock lock = manager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "OpenStation:setup");
            lock.setReferenceCounted(false);
            lock.acquire(WAKE_LOCK_TIMEOUT_MS);
            synchronized (this) {
                wakeLock = lock;
            }
            log("Процесс удерживается: foreground-сервис + PARTIAL_WAKE_LOCK (до 3 часов,"
                    + " продлевается на каждой стадии)");
        } catch (RuntimeException e) {
            log("WakeLock: " + InstallerEngine.brief(e));
        }
    }

    /**
     * Re-arms the wake lock timeout. The pipeline budget is ~154 minutes (BLE 5 +
     * OTA wait 90 + ADB/install), longer than one acquisition window, so every stage
     * extends the lock. Runs under {@code this} so it cannot re-acquire a lock that
     * {@link #cleanup(int)} has just detached and released.
     */
    private void renewWakeLock() {
        synchronized (this) {
            PowerManager.WakeLock lock = wakeLock;
            if (lock == null) {
                return;
            }
            try {
                lock.acquire(WAKE_LOCK_TIMEOUT_MS);
            } catch (RuntimeException e) {
                Log.w(TAG, "wake lock renew failed", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Config / listener plumbing
    // ------------------------------------------------------------------

    private static Config normalize(Config input) {
        Config cfg = new Config();
        cfg.wifiSsid = trim(input.wifiSsid);
        cfg.wifiPassword = input.wifiPassword == null ? "" : input.wifiPassword;
        cfg.stationSsid = trim(input.stationSsid);
        cfg.stationPassword = input.stationPassword == null ? "" : input.stationPassword;
        cfg.upstreamDns = input.upstreamDns;
        cfg.mode = input.mode == null ? Config.Mode.AUTO : input.mode;

        if (cfg.wifiSsid.isEmpty()) {
            throw new IllegalArgumentException("Не задан SSID точки доступа");
        }
        int ssidBytes = cfg.wifiSsid.getBytes(StandardCharsets.UTF_8).length;
        if (ssidBytes > 32) {
            throw new IllegalArgumentException(
                    "SSID точки доступа длиннее 32 байт (" + ssidBytes + ")");
        }
        if (cfg.wifiPassword.length() < 8 || cfg.wifiPassword.length() > 63) {
            throw new IllegalArgumentException(
                    "Пароль точки доступа должен быть 8–63 символа");
        }
        if (cfg.stationSsid.isEmpty()) {
            cfg.stationSsid = cfg.wifiSsid;
        }
        if (cfg.stationPassword.isEmpty()) {
            cfg.stationPassword = cfg.wifiPassword;
        }
        if (cfg.stationSsid.getBytes(StandardCharsets.UTF_8).length > 32) {
            throw new IllegalArgumentException("SSID станции длиннее 32 байт");
        }
        if (cfg.stationPassword.length() < 8 || cfg.stationPassword.length() > 63) {
            throw new IllegalArgumentException(
                    "Пароль Wi-Fi станции должен быть 8–63 символа");
        }
        return cfg;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private synchronized InstallerEngine engine() throws Exception {
        InstallerEngine current = engine;
        if (current == null) {
            current = new InstallerEngine(context, this::log);
            engine = current;
        }
        return current;
    }

    private void checkCancelled() throws InterruptedException, IOException {
        if (cancelled.get()) {
            throw new IOException("Отменено");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Отменено");
        }
    }

    private void sleep(long millis) throws InterruptedException, IOException {
        if (millis > 0) {
            Thread.sleep(millis);
        }
        checkCancelled();
    }

    private void stage(Stage stage, String detail) {
        renewWakeLock();
        Listener sink = listener;
        if (sink == null) {
            return;
        }
        try {
            sink.onStage(stage, detail == null ? "" : detail);
        } catch (RuntimeException e) {
            Log.w(TAG, "listener onStage failed", e);
        }
    }

    private void log(String line) {
        String clean = InstallerEngine.sanitize(line == null ? "" : line);
        Log.i(TAG, clean);
        Listener sink = listener;
        if (sink == null) {
            return;
        }
        try {
            sink.onLog(clean);
        } catch (RuntimeException e) {
            Log.w(TAG, "listener onLog failed", e);
        }
    }

    private void finish(boolean ok, String message) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        running = false;
        Listener sink = listener;
        if (sink == null) {
            return;
        }
        try {
            sink.onFinished(ok, message == null ? "" : message);
        } catch (RuntimeException e) {
            Log.w(TAG, "listener onFinished failed", e);
        }
    }
}
