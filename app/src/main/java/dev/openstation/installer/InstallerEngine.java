package dev.openstation.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Station discovery, compatibility gate, runtime root (AliceBridge kernel exploit),
 * payload staging and the two-phase OpenStation install.
 */
final class InstallerEngine {
    interface Logger {
        void log(String line);
    }

    /** Suppresses handshake chatter of background scans and probes. */
    static final AdbClient.Logger QUIET = line -> { };

    interface Progress {
        void progress(int percent, String stage);
    }

    static final String TAG = "OpenStationInstaller";
    static final String TMP = "/data/local/tmp";
    static final String DATA = "/data/local/openstation";
    static final String BRIDGE = "/data/local/tmp/alicebridge-max";
    static final int PORT = 5555;
    /**
     * The detached phase-1 wrapper writes its exit code here. The wrapper, not the
     * ADB session, owns the outcome: phase1.sh stops and starts init services
     * (system_server restart), which tears adbd down mid-script — a synchronous
     * shell.exec would lose its socket and the app would never learn the result.
     */
    static final String PHASE1_EXIT = DATA + "/phase1.exit";
    static final String PHASE1_STATE = DATA + "/phase1.state";
    static final String PHASE1_TMP_EXIT = TMP + "/os_phase1.exit";
    /**
     * The kit's adbd-watchdog contract (phase1.sh): while this file exists the
     * guard re-arms a stopped adbd; phase1.sh removes and re-creates it around its
     * own `stop`, so exactly one guard owns the file at a time.
     */
    static final String GUARD_PID = DATA + "/tmp_guard.pid";

    static final String BUILD_0921 = "PPR1.180610.011.5000000921";
    static final String HASH_ROOT_BRIDGE =
            "f53c3e127a95b8f78b0934ccea73382964d35fd7b3dd21b8b0ce258f50704474";
    static final String HASH_PERMISSIVE =
            "53d9aa327156066c994ae18e842619adbf9072e14b7ab12b8deb2c9e3b7baa74";
    static final String HASH_DAEMON =
            "237432b516834f8313aabe54e8a0d83dd57ce568308089fd5181d1548c27dff0";
    static final String HASH_OS_BOOT =
            "47b440ad55c0b47768e238259584268950e8c3d501e6f568774e47ef097b4b20";
    static final String PERMISSIVE_FLIP_ADDR_0921 = "0x291352c";

    /**
     * Push retry budget: one initial attempt plus eight reconnects. The guard
     * restarts a stopped adbd within ~3 s, but after a system_server restart the
     * station can keep adbd down for up to a minute — the delays grow to cover
     * that window instead of giving up after 30 s as gate 25 did (the run died
     * with ECONNREFUSED nine seconds after adbd went away).
     */
    static final int PUSH_MAX_ATTEMPTS = 9;
    private static final int[] PUSH_RETRY_DELAYS_MS =
            {2000, 3000, 5000, 8000, 12000, 20000, 30000, 45000};

    static final class Station {
        String ip;
        String adbIdentity = "";
        boolean adbRoot;
        final Map<String, String> props = new LinkedHashMap<>();

        String prop(String key) {
            String v = props.get(key);
            return v == null ? "" : v.trim();
        }

        boolean looksLikeMax() {
            String dev = prop("AB_DEVICE");
            String platform = prop("AB_PLATFORM");
            String buildname = prop("AB_BUILDNAME");
            return "yandexstation_2".equals(dev)
                    || "yandexstation_2".equals(platform)
                    || "yandexstation_2".equals(buildname);
        }

        /** The kit (payload, scripts, daemon) exists only for the 0921 build. */
        boolean supportedBuild() {
            return BUILD_0921.equals(prop("AB_BUILD_ID"))
                    || BUILD_0921.equals(prop("AB_DISPLAY_ID"));
        }

        boolean exploitBuild() {
            boolean sdkOk = "28".equals(prop("AB_SDK"));
            boolean buildOk = supportedBuild();
            String kernel = prop("AB_KERNEL");
            boolean kernelOk = kernel.matches("4\\.9\\.113(?:[-+].*)?");
            boolean archOk = "aarch64".equals(prop("AB_ARCH"));
            boolean bootOk = !prop("AB_BOOT").isEmpty();
            return sdkOk && buildOk && kernelOk && archOk && bootOk;
        }

        String describe() {
            return prop("AB_DEVICE") + " / " + prop("AB_SDK") + " / "
                    + prop("AB_BUILD_ID") + " / " + prop("AB_KERNEL") + " / " + prop("AB_ARCH");
        }
    }

    private final Context context;
    private final Logger log;
    private final AdbCrypto crypto;
    private final SharedPreferences prefs;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    InstallerEngine(Context context, Logger log) throws Exception {
        this.context = context.getApplicationContext();
        this.log = log;
        this.prefs = this.context.getSharedPreferences("openstation-installer", Context.MODE_PRIVATE);
        this.crypto = AdbCrypto.loadOrCreate(
                new java.io.File(this.context.getFilesDir(), "adb"));
    }

    void cancel() {
        cancelled.set(true);
        AdbClient.closeActive();
    }

    boolean isCancelled() {
        return cancelled.get();
    }

    // ------------------------------------------------------------------
    // Discovery
    // ------------------------------------------------------------------

    private static final String PROBE_SCRIPT =
            "echo AB_PLATFORM=$(getprop ro.yndx.quasar.platform)\n"
                    + "echo AB_DEVICE=$(getprop ro.product.device)\n"
                    + "echo AB_BOARD=$(getprop ro.board.platform)\n"
                    + "echo AB_SDK=$(getprop ro.build.version.sdk)\n"
                    + "echo AB_BUILD_ID=$(getprop ro.build.id)\n"
                    + "echo AB_DISPLAY_ID=$(getprop ro.build.display.id)\n"
                    + "echo AB_BUILDNAME=$(cat /etc/buildname 2>/dev/null)\n"
                    + "echo AB_KERNEL=$(uname -r)\n"
                    + "echo AB_ARCH=$(uname -m)\n"
                    + "echo AB_BOOT=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)\n"
                    + "echo AB_MAC=$(cat /sys/class/net/wlan0/address 2>/dev/null)\n"
                    + "echo AB_UID=$(id -u)\n";

    private Station probe(AdbClient adb, String ip) throws Exception {
        AdbClient.ShellResult r = adb.shell(PROBE_SCRIPT, 20);
        Station s = new Station();
        s.ip = ip;
        for (String line : r.stdout.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("AB_")) {
                continue;
            }
            int eq = t.indexOf('=');
            if (eq > 0) {
                s.props.put(t.substring(0, eq), t.substring(eq + 1).trim());
            }
        }
        s.adbIdentity = adb.shell("id", 10).stdout.trim();
        s.adbRoot = s.adbIdentity.startsWith("uid=0");
        if (!s.props.containsKey("AB_UID")) {
            throw new IOException("Не удалось прочитать параметры станции (ответ: " + r.stdout.trim() + ")");
        }
        return s;
    }

    Station connectAndProbe(String ip, int authTimeoutMs) throws Exception {
        return connectAndProbe(ip, 6000, authTimeoutMs);
    }

    Station connectAndProbe(String ip, int connectTimeoutMs, int authTimeoutMs) throws Exception {
        return connectAndProbe(ip, connectTimeoutMs, authTimeoutMs, log::log);
    }

    Station connectAndProbe(String ip, int connectTimeoutMs, int authTimeoutMs,
                            AdbClient.Logger logger) throws Exception {
        AdbClient adb = AdbClient.connect(ip, PORT, crypto, logger, connectTimeoutMs, authTimeoutMs);
        try {
            return probe(adb, ip);
        } finally {
            adb.close();
        }
    }

    /**
     * Tries the manual/saved address first (with the long auth window so the
     * operator can approve the key prompt on the TV), then scans the /24 Wi-Fi
     * subnet with short timeouts.
     */
    Station discover(String manualIp) throws Exception {
        List<String> ordered = new ArrayList<>();
        if (manualIp != null && !manualIp.trim().isEmpty()) {
            ordered.add(manualIp.trim());
        }
        String saved = prefs.getString("last_ip", "");
        if (!saved.isEmpty() && !ordered.contains(saved)) {
            ordered.add(saved);
        }
        ordered.add("station-max.local");

        Station manualNotMax = null;
        boolean manualGiven = manualIp != null && !manualIp.trim().isEmpty();
        for (String ip : ordered) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            log.log("Проверка " + ip + "… (если на станции появится запрос отладки — подтвердите его пультом)");
            try {
                Station s = connectAndProbe(ip, 240_000);
                if (!s.looksLikeMax()) {
                    // The subnet scan always filters this; manual and saved
                    // addresses must be filtered too.
                    log.log("  " + ip + ": ADB отвечает, но это не Станция Макс: " + s.describe());
                    if (manualGiven && ip.equals(manualIp.trim())) {
                        manualNotMax = s;
                    }
                    continue;
                }
                prefs.edit().putString("last_ip", s.ip).apply();
                return s;
            } catch (Exception e) {
                log.log("  " + ip + ": " + brief(e));
                Log.d(TAG, "probe " + ip + " failed", e);
            }
        }

        if (manualGiven) {
            if (manualNotMax != null) {
                throw new IOException("ADB на " + manualIp.trim()
                        + " отвечает, но это не Yandex Station Max (yandexstation_2): "
                        + manualNotMax.describe());
            }
            throw new IOException("Станция " + manualIp.trim() + " не отвечает по ADB (порт 5555). "
                    + "Проверьте IP и включённую отладку.");
        }

        log.log("Станция не найдена по известным адресам, сканирую подсеть…");
        List<String> hosts = wifiSubnetHosts(true);
        if (hosts.isEmpty()) {
            throw new IOException("Телефон не подключён к Wi-Fi. Введите IP станции вручную.");
        }
        Station found = scanHosts(hosts, true);
        if (found != null) {
            prefs.edit().putString("last_ip", found.ip).apply();
            return found;
        }
        throw new IOException("Не нашел станцию в подсети. Введите IP вручную "
                + "(настройки Wi-Fi станции или роутер).");
    }

    private Station scanHosts(List<String> hosts, boolean verbose) throws IOException {
        ExecutorService pool = Executors.newFixedThreadPool(48);
        List<Future<Station>> futures = new ArrayList<>();
        try {
            for (String host : hosts) {
                futures.add(pool.submit(() -> connectAndProbe(host, 800, 1500,
                        verbose ? log::log : QUIET)));
            }
            for (Future<Station> f : futures) {
                if (cancelled.get()) {
                    throw new IOException("Отменено");
                }
                try {
                    Station s = f.get(6, TimeUnit.SECONDS);
                    if (s == null) {
                        continue;
                    }
                    if (s.looksLikeMax()) {
                        return s;
                    }
                    if (verbose) {
                        log.log("  Найден adb на " + s.ip + ", но это не Станция Макс: " + s.describe());
                    }
                } catch (Exception ignored) {
                    // Host has no adb listener: normal for most of the subnet.
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return null;
    }

    /**
     * All addresses of the /24 that contains {@code ip}, minus {@code ip} itself.
     * Needed because in hotspot mode DhcpInfo describes the AP, not the station's
     * LAN, so the last known station address is a better scan anchor.
     */
    static List<String> subnetHostsOf(String ip) {
        String address = ip == null ? "" : ip.trim();
        if (address.indexOf(':') >= 0) {
            return Collections.emptyList();
        }
        String[] parts = address.split("\\.");
        if (parts.length != 4) {
            return Collections.emptyList();
        }
        for (String octet : parts) {
            try {
                int value = Integer.parseInt(octet);
                if (value < 0 || value > 255 || !Integer.toString(value).equals(octet)) {
                    return Collections.emptyList();
                }
            } catch (NumberFormatException e) {
                return Collections.emptyList();
            }
        }
        String prefix = parts[0] + "." + parts[1] + "." + parts[2] + ".";
        List<String> hosts = new ArrayList<>();
        for (int i = 1; i < 255; i++) {
            String host = prefix + i;
            if (!host.equals(address)) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    /** Wi-Fi subnet addresses plus the last known station /24, without duplicates. */
    static List<String> bootScanCandidates(String current, List<String> wifiHosts) {
        List<String> hosts = new ArrayList<>(wifiHosts);
        for (String host : subnetHostsOf(current)) {
            if (!hosts.contains(host)) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    private List<String> wifiSubnetHosts(boolean verbose) {
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) {
                return Collections.emptyList();
            }
            DhcpInfo dhcp = wm.getDhcpInfo();
            if (dhcp == null || dhcp.ipAddress == 0) {
                return Collections.emptyList();
            }
            int ip = dhcp.ipAddress;
            String self = (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "."
                    + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
            String prefix = self.substring(0, self.lastIndexOf('.') + 1);
            List<String> hosts = new ArrayList<>();
            for (int i = 1; i < 255; i++) {
                String host = prefix + i;
                if (!host.equals(self)) {
                    hosts.add(host);
                }
            }
            if (verbose) {
                log.log("Сканирую " + prefix + "0/24 с телефона " + self);
            }
            return hosts;
        } catch (Exception e) {
            Log.w(TAG, "wifi subnet", e);
            return Collections.emptyList();
        }
    }

    // ------------------------------------------------------------------
    // Install
    // ------------------------------------------------------------------

    void install(Station station, Progress progress) throws Exception {
        if (cancelled.get()) {
            throw new IOException("Отменено");
        }
        progress.progress(0, "Подключение");
        log.log("Подключение к " + station.ip + ":" + PORT);
        AdbClient adb = AdbClient.connect(station.ip, PORT, crypto, log::log, 8000, 240_000);
        try {
            station = probe(adb, station.ip);
            log.log("Станция: " + station.describe());
            log.log("ADB: " + station.adbIdentity);
            if (!station.looksLikeMax()) {
                throw new IOException("Это не Yandex Station Max (yandexstation_2): " + station.describe());
            }
            // install() is also reachable from MainActivity without doCheck(), so the
            // build gate must live here, before the adbRoot/exploit branch: the entire
            // kit (payload, scripts, daemon) only exists for 0921, root adb or not.
            if (!station.supportedBuild()) {
                throw new IOException("Установщик поддерживает только Station Max со сборкой "
                        + BUILD_0921 + " (Android 9). Обнаружено: " + station.describe());
            }
            // Stage the public key while ADB is still the plain shell channel: every
            // later publish (root bridge included) must reference a file, never inline
            // the ~500-byte key into a command (04:34 run: "Команда root-bridge
            // слишком длинная", so the key never reached adb_keys at all).
            stageAdbKey(adb);

            RootBridge bridge = null;
            AdbClient pushAdb = null;
            String bootKey = null;
            boolean permissiveApplied = false;
            boolean phase1Started = false;
            boolean abortBeforePhase1 = false;
            boolean safeToUnlockBoot = false;
            // Boot identity for every reconnect below: a station that rebooted mid-run
            // must never be continued blindly (the exploit writes only apply to the
            // boot they were made on, and phase 2 would run against the wrong state).
            final String expectedBoot = station.prop("AB_BOOT");
            try {
                if (station.adbRoot) {
                    log.log("ADB уже работает от root — эксплойт не требуется");
                    publishAdbKey(adb);
                    pushAdb = adb;
                    safeToUnlockBoot = true;
                } else {
                    if (!station.exploitBuild()) {
                        throw new IOException("ADB на станции не root, а эксплойт требует Android 9 "
                                + "(SDK 28), ядро 4.9.113, aarch64 и доступный boot_id. "
                                + "Обнаружено: " + station.describe());
                    }
                    String boot = station.prop("AB_BOOT");
                    bootKey = "max_attempt_" + boot;
                    if (prefs.getBoolean(bootKey, false)) {
                        throw new IOException("Попытка root на этой загрузке станции уже выполнялась. "
                                + "Перезагрузите станцию (выключите и включите в розетку) и повторите.");
                    }
                    if (hasActiveRootChannel(adb)) {
                        throw new IOException("На станции уже запущен процесс root-bridge / esc36449. "
                                + "Перезагрузите станцию по питанию и повторите.");
                    }

                    progress.progress(2, "Подготовка эксплойта");
                    holdProvisioningBeforeExploit(adb);
                    waitForStationSettle(adb);
                    stageExploit(adb);
                    // Mark the exploit session only after staging succeeded: a local failure
                    // before the exploit ran must not burn the boot. A retry-exhausted end
                    // clears it again — the kit retries prove nothing was written, so a
                    // rerun needs no power-cycle; any ambiguous outcome keeps the lock.
                    prefs.edit().putBoolean(bootKey, true).apply();
                    try {
                        BridgeSession session = openBridgeWithRetries(station.ip, boot, adb, progress);
                        adb = session.adb;
                        bridge = session.bridge;
                        safeToUnlockBoot = true;
                    } catch (RootBridge.PreLaunchTransportException e) {
                        safeToUnlockBoot = true;
                        throw e;
                    } catch (RootBridge.RetryableFailure e) {
                        safeToUnlockBoot = true;
                        prefs.edit().putBoolean(bootKey, false).apply();
                        throw new IOException("root-bridge не прошёл за отведённое время: "
                                + e.getMessage() + ". В /odm ничего не записано, станция не изменена. "
                                + "Дайте станции постоять пару минут и запустите установку ещё раз.", e);
                    }
                    log.log("Runtime root получен (uid=0, init-SID)");

                    progress.progress(6, "SELinux Permissive");
                    ensurePermissive(adb, bridge);
                    permissiveApplied = true;
                    publishAdbKey(bridge);
                    // Before anything heavy touches ADB: init stops adbd whenever
                    // sys.usb.config is reset (init.usb.rc `on property:sys.usb.config=none:
                    // stop adbd`) and adbd is a `disabled` service, so nothing brings it
                    // back on its own. The guard is a detached root shell that re-arms it
                    // within seconds. Without it the 00:09:09 run died mid-push with
                    // ECONNREFUSED while the station itself kept serving HTTP — adbd was
                    // stopped, not crashed, and never came back.
                    startAdbdGuard(bridge);
                    stopStockUpdaterProcess(bridge);
                    bridge.exec("killall -9 openstationd 2>/dev/null || true; "
                            + "rm -f " + DATA + "/openstationd 2>/dev/null || true; "
                            + "mkdir -p " + DATA + "/lib " + DATA + "/models/ru-vosk-small "
                            + DATA + "/backup", 30_000);
                    bridge.exec("chmod -R 777 " + DATA, 30_000);
                    // Isolate heavy sync file pushes onto a separate ADB connection so a transient
                    // Connection reset during 74 MB transfer never tears down the root bridge.
                    pushAdb = connectPushClient(station.ip, expectedBoot);
                }

                if (station.adbRoot) {
                    adb.shell("killall -9 openstationd 2>/dev/null || true; "
                            + "rm -f " + DATA + "/openstationd 2>/dev/null || true; "
                            + "mkdir -p " + DATA + "/lib " + DATA + "/models/ru-vosk-small "
                            + DATA + "/backup", 20);
                }

                progress.progress(8, "Передача компонентов");
                pushAdb = pushPayload(station.ip, pushAdb, expectedBoot, progress);
                pushAdb = pushScripts(station.ip, pushAdb, expectedBoot);
                if (station.adbRoot && pushAdb != null) {
                    adb = pushAdb;
                }

                // If adbd itself bounced on the station while pushAdb retried, recover bridge
                // cleanly only after verifying no orphan root-bridge channel remains in ps.
                if (bridge != null && (!adb.isAlive() || !bridgeAlive(bridge))) {
                    log.log("Соединение root-канала оборвалось до фазы 1 — переподключаю…");
                    bridge.close();
                    bridge = null;
                    adb.close();
                    if (pushAdb != null && pushAdb != adb) {
                        pushAdb.close();
                        pushAdb = null;
                    }
                    adb = connectPushClient(station.ip, expectedBoot);
                    if (hasActiveRootChannel(adb)) {
                        throw new IOException("На станции остался активный процесс root-bridge; "
                                + "перезагрузите станцию по питанию и повторите.");
                    }
                    BridgeSession recovered = openBridgeWithRetries(
                            station.ip, expectedBoot, adb, progress);
                    adb = recovered.adb;
                    bridge = recovered.bridge;
                    ensurePermissive(adb, bridge);
                } else if (pushAdb != null && pushAdb != adb) {
                    pushAdb.close();
                    pushAdb = null;
                }

                progress.progress(55, "Фаза 1: подготовка системы");
                phase1Started = true;
                // Phase 1 must not run on the ADB socket: it stops and starts init
                // services (system_server restart) and that reliably tears adbd down.
                // The wrapper below is a detached subshell whose stdio are files; it
                // survives the loss of adbd, writes its exit code and reboots the
                // station itself on success. The app watches the file, not the socket.
                if (bridge != null) {
                    String out = bridge.exec(phase1StartCommand(), 60_000);
                    if (!out.contains("AB_PHASE1_STARTED")) {
                        throw new IOException("Не удалось запустить фазу 1: " + lastLines(out, 4));
                    }
                } else {
                    AdbClient.ShellResult r = adb.shell(phase1StartCommand(), 60);
                    if (!r.stdout.contains("AB_PHASE1_STARTED")) {
                        throw new IOException("Не удалось запустить фазу 1: "
                                + lastLines(r.stdout + r.stderr, 4));
                    }
                }
                log.log("Фаза 1 запущена отдельной сессией: итог — в " + PHASE1_EXIT
                        + ", успешный финал сам перезагружает станцию");
            } catch (Exception e) {
                if (!phase1Started) {
                    abortBeforePhase1 = true;
                }
                throw e;
            } finally {
                if (pushAdb != null && pushAdb != adb) {
                    pushAdb.close();
                }
                if (bridge != null) {
                    bridge.close();
                }
                adb.close();
                if (abortBeforePhase1 && safeToUnlockBoot && bootKey != null
                        && prefs.getBoolean(bootKey, false)
                        && !cancelled.get() && confirmNoActiveRootChannel(station.ip)) {
                    prefs.edit().putBoolean(bootKey, false).apply();
                }
            }

            progress.progress(76, "Фаза 1 и перезагрузка станции");
            Station booted = awaitPhase1(station.ip, expectedBoot, progress);
            log.log("Станция загрузилась: " + booted.describe());

            progress.progress(82, "Фаза 2: передача приложений");
            AdbClient adb2 = AdbClient.connect(booted.ip, PORT, crypto, log::log, 8000, 240_000);
            try {
                adb2 = pushPhase2Files(booted.ip, adb2, booted.prop("AB_BOOT"));
                if (cancelled.get()) {
                    throw new IOException("Отменено");
                }
                progress.progress(90, "Фаза 2: установка и проверка приложений");
                // Only file transfer is repeatable. A missing reply does not mean pm failed.
                AdbClient.ShellResult r;
                try {
                    r = adb2.shell("/system/bin/sh " + TMP + "/os_phase2.sh 2>&1", 1200);
                } catch (IOException e) {
                    log.log("Фаза 2: " + brief(e));
                    if (!cancelled.get() && adb2.isAlive()) {
                        logPhase2Diagnostics(adb2);
                    }
                    throw new IOException(cancelled.get() ? "Отменено" : Phase2Result.NO_REPLY, e);
                }
                if (cancelled.get()) {
                    throw new IOException("Отменено");
                }
                String output = sanitize(r.stdout);
                log.log(output);
                if (!r.stderr.isEmpty()) {
                    log.log(sanitize(r.stderr));
                }
                try {
                    Phase2Result.verify(r.exitCode, output);
                } catch (IOException e) {
                    logPhase2Diagnostics(adb2);
                    throw e;
                }
                log.log("Фаза 2: оба APK, клавиатура, домашний экран и openstationd проверены");
            } finally {
                if (adb2 != null) {
                    adb2.close();
                }
            }

            prefs.edit().putString("last_ip", booted.ip)
                    .putString("installed_version", "2.0.3")
                    .apply();
            progress.progress(100, "Готово");
            log.log("OpenStation 2.0.3 установлен. Веб-пульт: http://" + booted.ip + ":8080/#wizard");
        } finally {
            adb.close();
        }
    }

    /**
     * Hidden diagnostics (adb shell am start ... --es selftest IP):
     * verifies the two transports the installer depends on — a 5 MB sync push
     * and an interactive shell stream — without touching the station.
     */
    void selfTest(String ip) throws Exception {
        log.log("SELF-TEST: подключение к " + ip);
        AdbClient.setDebug(true);
        AdbClient adb = AdbClient.connect(ip, PORT, crypto, log::log, 8000, 120_000);
        try {
            byte[] data = new byte[5 * 1024 * 1024];
            new java.util.Random(42).nextBytes(data);
            String remote = TMP + "/ost_selftest.bin";
            log.log("SELF-TEST: передача 5 МБ…");
            adb.pushBytes(data, remote, null);
            String want = sha256(data);
            AdbClient.ShellResult r = adb.shell(
                    "sha256sum " + remote + " | cut -d' ' -f1; wc -c < " + remote, 120);
            log.log("SELF-TEST: станция " + r.stdout.replace("\n", " ").trim());
            if (!r.stdout.contains(want)) {
                throw new IOException("SELF-TEST: SHA-256 не совпал (ожидалось " + want + ")");
            }
            log.log("SELF-TEST: sync push OK");

            AdbClient.ShellStream stream = adb.openShellStream(
                    "sh -c 'read line; echo GOT:$line'");
            try {
                stream.writeLine("openstation-stream");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                boolean got = false;
                while (System.nanoTime() < deadline) {
                    String line = stream.readLine(1000);
                    if (line == null) {
                        continue;
                    }
                    if (line.contains("GOT:openstation-stream")) {
                        got = true;
                        break;
                    }
                }
                if (!got) {
                    throw new IOException("SELF-TEST: shell-поток не вернул строку");
                }
            } finally {
                stream.close();
            }
            log.log("SELF-TEST: shell stream OK");
            adb.shell("rm -f " + remote, 20);
            log.log("SELF-TEST: ВСЁ OK");
        } finally {
            AdbClient.setDebug(false);
            adb.close();
        }
    }

    // ------------------------------------------------------------------
    // Staging helpers
    // ------------------------------------------------------------------

    /**
     * The kit warns not to install right after boot: the Mali reclaim race the kernel
     * exploit depends on fails under boot-time load (observed on hardware: scan phase
     * failed ~20 s after the post-OTA boot). Wait for a couple of minutes of uptime
     * before the first attempt; the retry loop covers whatever remains.
     */
    static final int SETTLE_UPTIME_SECONDS = 150;

    static String holdProvisioningCommand() {
        return "PRE_PROV=$(settings get global device_provisioned 2>/dev/null | tr -d '\\r\\n'); "
                + "PRE_ADB=$(settings get global adb_enabled 2>/dev/null | tr -d '\\r\\n'); "
                + "PRE_DEV=$(settings get global development_settings_enabled 2>/dev/null | tr -d '\\r\\n'); "
                + "[ \"$PRE_PROV\" = \"0\" ] || settings put global device_provisioned 0 2>/dev/null || true; "
                + "[ \"$PRE_ADB\" = \"1\" ] || settings put global adb_enabled 1 2>/dev/null || true; "
                + "SUW_OUT=$( (pm disable-user --user 0 com.yandex.tv.setupwizard "
                + "|| cmd package disable-user --user 0 com.yandex.tv.setupwizard) 2>&1 ); SUW_RC=$?; "
                + "UPD_OUT=$( (pm disable-user --user 0 com.yandex.launcher.updaterapp "
                + "|| cmd package disable-user --user 0 com.yandex.launcher.updaterapp) 2>&1 ); UPD_RC=$?; "
                + "am force-stop com.yandex.tv.setupwizard 2>/dev/null || true; "
                + "am force-stop com.yandex.launcher.updaterapp 2>/dev/null || true; "
                + "PROV=$(settings get global device_provisioned 2>/dev/null | tr -d '\\r\\n'); "
                + "ADB_EN=$(settings get global adb_enabled 2>/dev/null | tr -d '\\r\\n'); "
                + "DEV_EN=$(settings get global development_settings_enabled 2>/dev/null | tr -d '\\r\\n'); "
                + "DIS=$(pm list packages -d 2>/dev/null | grep -E 'setupwizard|updaterapp' | sed 's/^package://' | tr '\\n' ',' | tr -d '\\r'); "
                // On 0921 the updater is a protected package: pm throws a huge
                // SecurityException stack that used to flood every re-hold. Report it
                // as one token; other failures keep only the first 120 chars.
                + "UPD_NOTE=''; case \"$UPD_OUT\" in *'Cannot disable a protected package'*) UPD_NOTE=' UPD=protected';; esac; "
                + "ERR=\"\"; "
                + "[ \"$SUW_RC\" -eq 0 ] || ERR=\"$ERR SUW_ERR=[$(printf '%s' \"$SUW_OUT\" | tr '\\r\\n' ' ' | cut -c1-120)]\"; "
                + "[ \"$UPD_RC\" -eq 0 ] || [ -n \"$UPD_NOTE\" ] || ERR=\"$ERR UPD_ERR=[$(printf '%s' \"$UPD_OUT\" | tr '\\r\\n' ' ' | cut -c1-120)]\"; "
                + "echo \"PRE_PROV=$PRE_PROV PRE_ADB=$PRE_ADB PRE_DEV=$PRE_DEV "
                + "PROV=$PROV ADB_EN=$ADB_EN DEV_EN=$DEV_EN "
                + "SUW_RC=$SUW_RC UPD_RC=$UPD_RC DIS=[$DIS]$UPD_NOTE$ERR\"";
    }

    private void holdProvisioningBeforeExploit(AdbClient adb) {
        try {
            AdbClient.ShellResult r = adb.shell(holdProvisioningCommand(), 15);
            String out = sanitize(r.stdout).trim();
            if (!out.isEmpty()) {
                log.log("Pre-exploit hold (SetupWizard/Updater/BrickController): " + out);
            } else {
                log.log("Pre-exploit hold: empty stdout (exit=" + r.exitCode
                        + ", err=" + sanitize(r.stderr).trim() + ")");
            }
        } catch (Exception e) {
            log.log("Pre-exploit hold skipped: " + brief(e));
        }
    }

    private void reholdProvisioningOnRetry(AdbClient adb, int attempt) {
        try {
            AdbClient.ShellResult r = adb.shell(holdProvisioningCommand(), 15);
            String out = sanitize(r.stdout).trim();
            boolean updaterOk = out.contains("UPD_RC=0") || out.contains("UPD=protected");
            boolean ok = out.contains("PROV=0") && out.contains("ADB_EN=1")
                    && out.contains("SUW_RC=0") && updaterOk;
            if (!ok || attempt == 2) {
                log.log("Pre-exploit re-hold (attempt " + attempt + "): " + out);
            }
        } catch (Exception e) {
            log.log("Pre-exploit re-hold (attempt " + attempt + ") skipped: " + brief(e));
        }
    }

    private void waitForStationSettle(AdbClient adb) throws Exception {
        try {
            AdbClient.ShellResult up = adb.shell("cat /proc/uptime", 10);
            String first = up.stdout.trim().split("\\s+")[0];
            long seconds = (long) Double.parseDouble(first);
            long wait = SETTLE_UPTIME_SECONDS - seconds;
            if (wait > 0) {
                log.log("Станция загрузилась " + seconds + " с назад — жду " + wait
                        + " с, чтобы эксплойт не попал на загрузку");
                Thread.sleep(wait * 1000L);
            } else {
                log.log("Uptime станции: " + seconds + " с — пауза перед эксплойтом не требуется");
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.log("Не удалось прочитать uptime станции (" + brief(e) + "), пробую без паузы");
        }
    }

    // Kit policy (hybrid/station-max.sh): BOOTSTRAP_ATTEMPTS=20, BOOTSTRAP_BUDGET=600 s,
    // backoff "2 3 5 5 10 10 15 20" (last repeats), per-attempt timeout min(remaining, 300) s.
    static final int EXPLOIT_ATTEMPTS = 20;
    static final long EXPLOIT_BUDGET_MS = 600_000L;
    static final int EXPLOIT_ATTEMPT_TIMEOUT_MS = 300_000;
    static final int[] EXPLOIT_BACKOFF_S = {2, 3, 5, 5, 10, 10, 15, 20};

    /** Backoff after the given 1-based attempt; the last value repeats. */
    static int retryDelaySeconds(int attempt) {
        return EXPLOIT_BACKOFF_S[Math.min(Math.max(attempt, 1) - 1, EXPLOIT_BACKOFF_S.length - 1)];
    }

    /** Per-attempt bound: min(remaining budget, 300 s), never negative. */
    static int attemptTimeoutMs(long remainingMs) {
        return (int) Math.min(EXPLOIT_ATTEMPT_TIMEOUT_MS, Math.max(remainingMs, 0));
    }

    private static final class BridgeSession {
        final AdbClient adb;
        final RootBridge bridge;

        BridgeSession(AdbClient adb, RootBridge bridge) {
            this.adb = adb;
            this.bridge = bridge;
        }
    }

    private BridgeSession openBridgeWithRetries(String ip, String expectedBoot,
                                                AdbClient initialAdb, Progress progress) throws Exception {
        long started = System.currentTimeMillis();
        AdbClient curAdb = initialAdb;
        int transportReconnects = 0;
        for (int attempt = 1; attempt <= EXPLOIT_ATTEMPTS; ) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            long remaining = EXPLOIT_BUDGET_MS - (System.currentTimeMillis() - started);
            if (remaining < 5_000) {
                throw new RootBridge.RetryableFailure("бюджет " + (EXPLOIT_BUDGET_MS / 1000)
                        + " с исчерпан после " + (attempt - 1) + " попыток");
            }
            if (!curAdb.isAlive()) {
                closeQuietly(curAdb);
                curAdb = reconnectBootstrapAdb(ip, expectedBoot, remaining);
            }
            int timeout = attemptTimeoutMs(remaining);
            progress.progress(2, "Эксплойт: попытка " + attempt + "/" + EXPLOIT_ATTEMPTS);
            if (attempt > 1) {
                log.log("root-bridge: попытка " + attempt + "/" + EXPLOIT_ATTEMPTS);
            }
            try {
                RootBridge bridge = RootBridge.open(curAdb, log::log, timeout);
                return new BridgeSession(curAdb, bridge);
            } catch (RootBridge.PreLaunchTransportException e) {
                transportReconnects++;
                long left = EXPLOIT_BUDGET_MS - (System.currentTimeMillis() - started);
                if (cancelled.get() || transportReconnects > 10 || left < 15_000) {
                    throw e;
                }
                log.log("Потеряна связь ADB до запуска эксплойта (" + brief(e)
                        + ") — переподключаю ADB…");
                closeQuietly(curAdb);
                curAdb = reconnectBootstrapAdb(ip, expectedBoot, left);
                // Re-running ps only: did not consume a Mali attempt.
            } catch (RootBridge.PostLaunchTransportException e) {
                long left = EXPLOIT_BUDGET_MS - (System.currentTimeMillis() - started);
                if (attempt >= EXPLOIT_ATTEMPTS || left < 15_000 || cancelled.get()) {
                    throw e;
                }
                log.log("Связь ADB оборвалась во время попытки " + attempt + " (" + brief(e)
                        + ") — жду возвращения ADB и очистки канала…");
                closeQuietly(curAdb);
                curAdb = reconnectBootstrapAdb(ip, expectedBoot, left);
                int delay = retryDelaySeconds(attempt);
                attempt++;
                reholdProvisioningOnRetry(curAdb, attempt);
                Thread.sleep(delay * 1000L);
            } catch (RootBridge.RetryableFailure e) {
                long left = EXPLOIT_BUDGET_MS - (System.currentTimeMillis() - started);
                if (attempt >= EXPLOIT_ATTEMPTS || left < 5_000) {
                    throw new RootBridge.RetryableFailure(e.getMessage() + " (попыток: " + attempt + ")");
                }
                int delay = retryDelaySeconds(attempt);
                log.log("root-bridge: попытка " + attempt + " не прошла: " + e.getMessage()
                        + " — повтор через " + delay + " с");
                attempt++;
                reholdProvisioningOnRetry(curAdb, attempt);
                Thread.sleep(delay * 1000L);
            }
        }
        throw new RootBridge.RetryableFailure("попытки исчерпаны");
    }

    /** Reconnects ADB after a transient drop during bootstrap and verifies no second channel runs. */
    private AdbClient reconnectBootstrapAdb(String ip, String expectedBoot, long budgetMs)
            throws Exception {
        long windowMs = Math.min(90_000L, Math.max(15_000L, budgetMs - 5_000L));
        log.log("ADB: соединение с " + ip + " закрыто — жду возврата порта 5555 (до "
                + (windowMs / 1000L) + " с)…");
        long deadline = System.currentTimeMillis() + windowMs;
        IOException last = null;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            AdbClient cand = null;
            try {
                cand = AdbClient.connect(ip, PORT, crypto, log::log, 5000, 30_000);
                Station recheck = probe(cand, ip);
                String nowBoot = recheck.prop("AB_BOOT");
                if (expectedBoot != null && !expectedBoot.isEmpty()) {
                    if (nowBoot.isEmpty()) {
                        throw new IOException("ADB: не удалось прочитать boot_id станции");
                    }
                    if (!expectedBoot.equals(nowBoot)) {
                        throw new IOException("Станция перезагрузилась во время получения root (новый boot_id). "
                                + "Перезапустите установку.");
                    }
                }
                waitForNoActiveRootChannel(cand, 30_000L);
                log.log("ADB: соединение восстановлено (" + ip + ")");
                return cand;
            } catch (IOException e) {
                closeQuietly(cand);
                last = e;
                if (e.getMessage() != null && e.getMessage().contains("перезагрузилась")) {
                    throw e;
                }
                sleepInterruptibly(2500);
            }
        }
        throw last != null ? last : new IOException("ADB не вернулся после обрыва на " + ip);
    }

    private void waitForNoActiveRootChannel(AdbClient adb, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            if (!hasActiveRootChannel(adb)) {
                return;
            }
            sleepInterruptibly(2000);
        }
        throw new IOException("На станции остался активный процесс root-bridge / esc36449; "
                + "перезагрузите станцию по питанию и повторите.");
    }

    /**
     * Starts the detached adbd guard right after root. The guard must not depend on
     * the ADB socket it protects: `( setsid ... ) &` is a new session, its stdio are
     * /dev/null, and init does not own it — so it keeps running after `stop adbd`
     * and can re-arm the service. It exits when phase1.sh removes GUARD_PID (same
     * contract the kit's own guard uses) or after ~10 minutes.
     */
    private void startAdbdGuard(RootBridge bridge) {
        if (bridge == null) {
            return;
        }
        try {
            // The guard lives in $DATA, which is created only later for the payload; the
            // 01:25 run proved the old command ran `touch` before the directory existed,
            // the pid file was never created and the guard's loop `[ -f $PIDFILE ] || break`
            // exited on its first iteration. Create the directory here, refuse to pretend
            // the guard started when its script is missing, and verify the log it writes.
            String out = bridge.exec("mkdir -p " + DATA + "; rm -f " + GUARD_PID + "; "
                    + "if [ -f " + TMP + "/os_adbd_guard.sh ]; then "
                    + "touch " + GUARD_PID + "; "
                    + "( setsid sh " + TMP + "/os_adbd_guard.sh </dev/null >/dev/null 2>&1 "
                    + "|| sh " + TMP + "/os_adbd_guard.sh </dev/null >/dev/null 2>&1 ) "
                    + "</dev/null >/dev/null 2>&1 & echo AB_GUARD_STARTED; sleep 1; "
                    + "[ -s " + DATA + "/adbd-guard.log ] && echo AB_GUARD_ALIVE "
                    + "|| echo AB_GUARD_NO_LOG; "
                    + "else echo AB_GUARD_NO_SCRIPT; fi", 30_000);
            if (out.contains("AB_GUARD_ALIVE")) {
                log.log("Сторож adbd запущен: поднимет adbd, если init остановит его во время"
                        + " установки (лог " + DATA + "/adbd-guard.log)");
            } else if (out.contains("AB_GUARD_NO_SCRIPT")) {
                log.log("ВНИМАНИЕ: сторож adbd не запущен — на станции нет "
                        + TMP + "/os_adbd_guard.sh");
            } else {
                log.log("ВНИМАНИЕ: сторож adbd не оставил лог "
                        + DATA + "/adbd-guard.log — проверьте его вручную");
            }
        } catch (Exception e) {
            log.log("Не удалось запустить сторожа adbd: " + brief(e));
        }
    }

    /** Stops stock OTA process without touching PackageManager/USB state before phase 1 runs. */
    private void stopStockUpdaterProcess(RootBridge bridge) {
        if (bridge == null) {
            return;
        }
        try {
            bridge.exec("am force-stop com.yandex.launcher.updaterapp 2>/dev/null || true; "
                    + "rm -rf /data/ota_package 2>/dev/null || true", 15_000);
        } catch (Exception e) {
            log.log("force-stop updaterapp: " + brief(e));
        }
    }

    /**
     * One line because RootBridge.exec rejects newlines: remove a stale exit file,
     * run phase1 in a detached subshell, record its exit code, reboot on success.
     */
    static String phase1StartCommand() {
        return "rm -f " + PHASE1_EXIT + " " + PHASE1_STATE + " " + PHASE1_TMP_EXIT + "; "
                + "( /system/bin/sh " + TMP + "/os_phase1.sh </dev/null > "
                + DATA + "/install-phase1.log 2>&1; rc=$?; echo $rc > " + PHASE1_EXIT + "; "
                + "cp -f " + PHASE1_EXIT + " " + PHASE1_TMP_EXIT + " 2>/dev/null; "
                + "chmod 644 " + PHASE1_EXIT + " " + PHASE1_TMP_EXIT + " "
                + DATA + "/install-phase1.log 2>/dev/null; sync; "
                + "if [ $rc -eq 0 ]; then reboot 2>/dev/null || setprop sys.powerctl reboot; fi ) "
                + "</dev/null >/dev/null 2>&1 & echo AB_PHASE1_STARTED";
    }

    /**
     * Watches the detached phase 1 instead of its (dead) shell: reads PHASE1_EXIT,
     * reports a failure with the script's own log tail, and waits for the station to
     * come back on a different boot_id — the wrapper reboots only after exit 0.
     */
    private Station awaitPhase1(String ip, String bootBefore, Progress progress) throws Exception {
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MINUTES.toNanos(20);
        String current = ip;
        boolean reported = false;
        long nextScan = started + TimeUnit.SECONDS.toNanos(30);
        long nextNotice = started + TimeUnit.SECONDS.toNanos(60);
        long nextDiag = started + TimeUnit.SECONDS.toNanos(45);
        long doneSince = 0;
        boolean rebootSent = false;
        while (System.nanoTime() < deadline) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            AdbClient probeAdb = null;
            boolean connected = false;
            // The catch below deliberately ignores I/O errors from a station whose adbd is
            // down (phase1 restarts system_server), so the phase-1 failure must be carried
            // OUT of the try: an earlier version threw it inside, the same catch swallowed
            // it, and the app re-dumped the phase-1 log every 3 s for the whole 20-minute
            // budget (operator run 01:25, gate 27).
            IOException phaseFailure = null;
            try {
                // Polling is silent: a restarted adbd can ask for a key on every
                // reconnect, and repeating that every 3 s floods the journal.
                probeAdb = AdbClient.connect(current, PORT, crypto, QUIET, 4000, 20_000);
                connected = true;
                String bootNow = shellTrim(probeAdb, "cat /proc/sys/kernel/random/boot_id 2>/dev/null");
                String rc = shellTrim(probeAdb, "cat " + PHASE1_EXIT + " 2>/dev/null");
                if (rc.isEmpty()) {
                    // The exit file is written milliseconds before reboot; a second
                    // copy in /data/local/tmp and sync before reboot (gate 44) keep it
                    // across the reboot.
                    rc = shellTrim(probeAdb, "cat " + PHASE1_TMP_EXIT + " 2>/dev/null");
                }
                if (!rc.isEmpty() && !"0".equals(rc)) {
                    // The script wrote its exit file, so the station is reachable and
                    // the whole journal can be copied into the app log for the operator.
                    logPhaseTail(probeAdb, null);
                    String tail = safeShell(probeAdb,
                            "tail -n 16 " + DATA + "/install-phase1.log 2>/dev/null");
                    phaseFailure = new IOException("Фаза 1 завершилась с ошибкой (код " + rc
                            + "). " + lastLines(tail, 10));
                }
                boolean done = "0".equals(rc);
                boolean viaMarker = false;
                if (!done && rc.isEmpty()) {
                    // Durable success marker written and synced by phase1.sh itself
                    // before it returns (run 05:40: exit file vanished in the reboot
                    // while phase 1 had already succeeded and the station rebooted).
                    String state = shellTrim(probeAdb, "cat " + PHASE1_STATE + " 2>/dev/null");
                    if (state.contains("PHASE1_DONE=1")) {
                        done = true;
                        viaMarker = true;
                    }
                }
                if (done) {
                    if (!reported) {
                        reported = true;
                        doneSince = System.nanoTime();
                        log.log(viaMarker
                                ? "Фаза 1: на станции отметка PHASE1_DONE (exit-файл не сохранился) — станция перезагружается"
                                : "Фаза 1 завершена с кодом 0 — станция перезагружается");
                        progress.progress(72, "Перезагрузка станции");
                    }
                    boolean rebooted = !bootNow.isEmpty() && !bootBefore.equals(bootNow);
                    if (rebooted && isBootCompleted(probeAdb)) {
                        return probe(probeAdb, current);
                    }
                    if (!rebooted && !rebootSent && doneSince > 0
                            && System.nanoTime() - doneSince >= TimeUnit.SECONDS.toNanos(30)) {
                        rebootSent = true;
                        log.log("Фаза 1 завершена, но перезагрузка не началась — отправляю reboot");
                        try {
                            probeAdb.shell("reboot", 5);
                        } catch (IOException e) {
                            log.log("reboot через ADB не прошёл: " + brief(e));
                        }
                    }
                } else if (System.nanoTime() >= nextDiag) {
                    // Visibility when ADB answers but no report appears: show the
                    // station's own last phase-1 lines instead of waiting blind.
                    nextDiag = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    String tail = safeShell(probeAdb,
                            "tail -n 3 " + DATA + "/install-phase1.log 2>/dev/null");
                    String flat = sanitize(tail).replace('\n', ' ').replace('\r', ' ').trim();
                    if (flat.length() > 300) {
                        flat = flat.substring(flat.length() - 300);
                    }
                    long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
                    log.log("Фаза 1: ADB отвечает, отчёта нет (" + elapsedSec
                            + " с из 1200); install-phase1.log: "
                            + (flat.isEmpty() ? "не читается" : flat));
                }
            } catch (IOException e) {
                // adbd is down: phase1.sh stops/starts init services and the station
                // reboots at the end. Both are expected; keep polling.
            } finally {
                closeQuietly(probeAdb);
            }
            if (phaseFailure != null) {
                throw phaseFailure;
            }
            long nowNs = System.nanoTime();
            if (nowNs >= nextNotice) {
                nextNotice = nowNs + TimeUnit.SECONDS.toNanos(60);
                long elapsed = TimeUnit.NANOSECONDS.toSeconds(nowNs - started);
                log.log("Фаза 1: жду станцию (" + elapsed + " с из 1200; ADB "
                        + (connected ? "отвечает" : "недоступен")
                        + ") — перезагрузка 0921 занимает до 5 минут");
            }
            if (!connected) {
                // The hotspot lease can change across the reboot; re-scan the /24.
                long now = nowNs;
                if (now >= nextScan) {
                    nextScan = now + TimeUnit.SECONDS.toNanos(30);
                    List<String> hosts = bootScanCandidates(current, wifiSubnetHosts(false));
                    if (!hosts.isEmpty()) {
                        Station found = scanHosts(hosts, false);
                        if (found != null && !found.ip.equals(current)) {
                            log.log("Станция отвечает на новом адресе " + found.ip
                                    + " (было " + current + ")");
                            current = found.ip;
                            prefs.edit().putString("last_ip", current).apply();
                        }
                    }
                }
            }
            Thread.sleep(3000);
        }
        throw new IOException("Фаза 1 не отчиталась за 20 минут. Проверьте станцию по питанию "
                + "и запустите установку заново: " + PHASE1_EXIT + " и "
                + DATA + "/install-phase1.log остались на станции.");
    }

    private boolean isBootCompleted(AdbClient adb) {
        try {
            return "1".equals(sanitize(adb.shell("getprop sys.boot_completed", 10).stdout).trim());
        } catch (Exception e) {
            return false;
        }
    }

    private String shellTrim(AdbClient adb, String command) {
        try {
            return sanitize(adb.shell(command, 15).stdout).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void stageExploit(AdbClient adb) throws Exception {
        adb.shell("mkdir -p " + BRIDGE, 15);
        byte[] rootBridge = readAsset("exploit/root-bridge");
        byte[] permissive = readAsset("exploit/permissive");
        // The adbd guard is staged before the exploit, not after: the moment root is
        // confirmed it must be startable from the root shell, before any heavy ADB
        // traffic (the 74 MB payload) that a stopped adbd would kill mid-transfer.
        byte[] guard = new String(readAsset("scripts/adbd_guard.sh"), "UTF-8")
                .replace("\r\n", "\n").replace("\r", "").getBytes("UTF-8");
        String h1 = sha256(rootBridge);
        String h2 = sha256(permissive);
        String h3 = sha256(guard);
        if (!HASH_ROOT_BRIDGE.equals(h1) || !HASH_PERMISSIVE.equals(h2)) {
            throw new IOException("Встроенные бинарники эксплойта повреждены (APK пересобран?)");
        }
        log.log("Передача root-bridge (" + rootBridge.length + " Б)");
        adb.pushBytes(rootBridge, BRIDGE + "/root-bridge", null);
        log.log("Передача permissive (" + permissive.length + " Б)");
        adb.pushBytes(permissive, BRIDGE + "/permissive", null);
        adb.pushBytes(guard, TMP + "/os_adbd_guard.sh", null);
        AdbClient.ShellResult r = adb.shell(
                "chmod 755 " + BRIDGE + "/root-bridge " + BRIDGE + "/permissive "
                        + TMP + "/os_adbd_guard.sh; "
                        + "echo RB=$(sha256sum " + BRIDGE + "/root-bridge | cut -d' ' -f1); "
                        + "echo PM=$(sha256sum " + BRIDGE + "/permissive | cut -d' ' -f1); "
                        + "echo GD=$(sha256sum " + TMP + "/os_adbd_guard.sh | cut -d' ' -f1)", 60);
        boolean rbOk = r.stdout.contains("RB=" + HASH_ROOT_BRIDGE);
        boolean pmOk = r.stdout.contains("PM=" + HASH_PERMISSIVE);
        boolean gdOk = r.stdout.contains("GD=" + h3);
        if (!rbOk || !pmOk || !gdOk) {
            throw new IOException("Контрольные суммы эксплойта на станции не совпали: " + r.stdout.trim());
        }
        log.log("Эксплойт доставлен, SHA-256 подтверждены");
    }

    private void ensurePermissive(AdbClient adb, RootBridge bridge) throws IOException {
        String enforce = safeShell(adb, "getenforce");
        if ("Permissive".equalsIgnoreCase(enforce.trim())) {
            log.log("SELinux уже Permissive");
            return;
        }
        String out = "";
        if (bridge != null) {
            for (int i = 0; i < 4; i++) {
                try {
                    out = bridge.exec(BRIDGE + "/permissive esc-flip "
                            + PERMISSIVE_FLIP_ADDR_0921 + " 1 0", 60_000);
                } catch (Exception e) {
                    log.log("esc-flip permissive: " + brief(e));
                }
                enforce = safeShell(adb, "getenforce");
                if ("Permissive".equalsIgnoreCase(enforce.trim())) {
                    try {
                        bridge.exec("echo 0 > /sys/fs/selinux/enforce 2>/dev/null || setenforce 0 2>/dev/null || true", 5_000);
                    } catch (Exception ignored) {
                    }
                    log.log("SELinux переведён в Permissive (esc-flip + selinux/enforce sync)");
                    return;
                }
                try {
                    sleepInterruptibly(1500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        try {
            out = adb.shell(BRIDGE + "/permissive esc-permissive check", 120).stdout;
            if (!out.contains("PERMISSIVE")) {
                out = bridge.exec(BRIDGE + "/permissive esc-permissive check", 120_000);
            }
        } catch (Exception e) {
            log.log("Проверка permissive: " + brief(e));
        }
        enforce = safeShell(adb, "getenforce");
        if ("Permissive".equalsIgnoreCase(enforce.trim())) {
            log.log("SELinux уже Permissive");
            return;
        }
        try {
            if (bridge != null) {
                out = bridge.exec(BRIDGE + "/permissive esc-permissive", 180_000);
            }
        } catch (Exception e) {
            log.log("Включение permissive: " + brief(e));
        }
        enforce = safeShell(adb, "getenforce");
        if ("Permissive".equalsIgnoreCase(enforce.trim())) {
            log.log("SELinux переведён в Permissive");
            return;
        }
        // The 0921 kit treats "not Permissive" as fatal; unpacking and phase 1 on an
        // enforcing station would fail halfway with a much less useful error.
        throw new IOException("SELinux не переведён в Permissive (getenforce=" + enforce.trim()
                + "). Кит 0921 требует Permissive, установка остановлена. " + lastLines(out, 3));
    }

    /**
     * Installs the staged public key ({@link #stageAdbKey}) into the station's
     * adb_keys. The key itself never appears in the command: RootBridge rejects
     * commands over its length limit, and the 04:34 hardware run failed with
     * "Команда root-bridge слишком длинная" while the ~500-byte key was inlined
     * twice (append + readback).
     */
    static String adbKeyCommand() {
        String f = TMP + "/os_adb_key.txt";
        return "mkdir -p /data/misc/adb; "
                + "if [ -s " + f + " ]; then "
                + "grep -qxFf " + f + " /data/misc/adb/adb_keys 2>/dev/null || cat " + f
                + " >> /data/misc/adb/adb_keys; "
                + "chmod 640 /data/misc/adb/adb_keys 2>/dev/null || true; "
                + "chown system:shell /data/misc/adb/adb_keys 2>/dev/null || true; "
                + "restorecon /data/misc/adb/adb_keys 2>/dev/null || true; "
                + "else echo OS_KEY_MISSING; fi";
    }

    /**
     * Stages the installer's public key as a file on the station before root and
     * permission changes. Everything later — the root bridge, adbd publishes and
     * phase 1 — references this one file, so the key never has to fit into a
     * single shell command.
     */
    private void stageAdbKey(AdbClient adb) {
        try {
            String pub = crypto.publicKeyString();
            if (pub == null || pub.isEmpty()) {
                return;
            }
            adb.pushBytes((pub + "\n").getBytes("UTF-8"), TMP + "/os_adb_key.txt", null);
            log.log("Ключ ADB подготовлен на станции: " + TMP + "/os_adb_key.txt");
        } catch (Exception e) {
            log.log("ВНИМАНИЕ: не удалось подготовить ключ ADB на станции: " + brief(e));
        }
    }

    /**
     * Appends the installer's public key to the station's adb_keys and reads it back. The
     * readback matters: adbd loads the key list when it starts, so a key that is not in the
     * file cannot be accepted by the adbd that phase 1 restarts — and an earlier version
     * only logged that the append command "did not throw" (operator run 01:25, gate 27).
     */
    private void publishAdbKey(RootBridge bridge) {
        try {
            String cmd = adbKeyCommand();
            String out = bridge.exec(cmd
                    + "; echo AK=$(grep -cxFf " + TMP + "/os_adb_key.txt /data/misc/adb/adb_keys 2>/dev/null)"
                    + "; echo SEC=$(getprop ro.adb.secure 2>/dev/null)"
                    + "; ls -lZ /data/misc/adb/adb_keys 2>/dev/null", 30_000);
            if (out.contains("OS_KEY_MISSING")) {
                log.log("ВНИМАНИЕ: " + TMP + "/os_adb_key.txt отсутствует на станции — ключ ADB не добавлен");
                return;
            }
            String ak = grepValue(out, "AK=");
            String sec = grepValue(out, "SEC=");
            if (ak == null || "0".equals(ak)) {
                log.log("ВНИМАНИЕ: ключ ADB не виден в adb_keys станции (найдено: "
                        + (ak == null ? "?" : ak) + ", ro.adb.secure=" + (sec == null ? "?" : sec)
                        + ") — после перезапуска adbd может попросить подтверждение на ТВ");
            } else {
                log.log("Ключ ADB установщика в adb_keys станции (вхождений: " + ak
                        + ", ro.adb.secure=" + (sec == null ? "?" : sec) + ")");
            }
        } catch (Exception e) {
            log.log("Не удалось добавить ключ ADB: " + brief(e));
        }
    }

    private void publishAdbKey(AdbClient adb) {
        try {
            String cmd = adbKeyCommand();
            AdbClient.ShellResult r = adb.shell(cmd
                    + "; echo AK=$(grep -cxFf " + TMP + "/os_adb_key.txt /data/misc/adb/adb_keys 2>/dev/null)", 30);
            if (r.stdout.contains("OS_KEY_MISSING")) {
                log.log("ВНИМАНИЕ: " + TMP + "/os_adb_key.txt отсутствует на станции — ключ ADB не добавлен");
                return;
            }
            if (!r.ok()) {
                log.log("Не удалось добавить ключ ADB (adbd отказал)");
                return;
            }
            String ak = grepValue(r.stdout, "AK=");
            if (ak == null || "0".equals(ak)) {
                log.log("ВНИМАНИЕ: ключ ADB не виден в adb_keys станции (найдено: "
                        + (ak == null ? "?" : ak) + ")");
            } else {
                log.log("Ключ ADB установщика в adb_keys станции (вхождений: " + ak + ")");
            }
        } catch (Exception e) {
            log.log("Не удалось добавить ключ ADB: " + brief(e));
        }
    }

    /** Value of {@code NAME=<token>} in a shell echo line, or null when absent. */
    static String grepValue(String text, String prefix) {
        if (text == null) {
            return null;
        }
        int i = text.indexOf(prefix);
        if (i < 0) {
            return null;
        }
        int start = i + prefix.length();
        int end = start;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c == '\n' || c == '\r' || c == ' ' || c == '\t') {
                break;
            }
            end++;
        }
        return end > start ? text.substring(start, end) : null;
    }

    private AdbClient pushPayload(String ip, AdbClient adb, String expectedBoot, Progress progress)
            throws Exception {
        List<String[]> files = new ArrayList<>();
        files.add(new String[]{"firmware/openstationd", DATA + "/openstationd"});
        files.add(new String[]{"alice/lib/libonnxruntime.so", DATA + "/lib/libonnxruntime.so"});
        files.add(new String[]{"alice/lib/libsherpa-onnx-c-api.so", DATA + "/lib/libsherpa-onnx-c-api.so"});
        files.add(new String[]{"alice/models/silero_vad.int8.onnx", DATA + "/models/silero_vad.int8.onnx"});
        files.add(new String[]{"alice/models/ru-vosk-small/encoder.int8.onnx",
                DATA + "/models/ru-vosk-small/encoder.int8.onnx"});
        files.add(new String[]{"alice/models/ru-vosk-small/decoder.onnx",
                DATA + "/models/ru-vosk-small/decoder.onnx"});
        files.add(new String[]{"alice/models/ru-vosk-small/joiner.int8.onnx",
                DATA + "/models/ru-vosk-small/joiner.int8.onnx"});
        files.add(new String[]{"alice/models/ru-vosk-small/tokens.txt",
                DATA + "/models/ru-vosk-small/tokens.txt"});
        files.add(new String[]{"alice/cacert.pem", DATA + "/cacert.pem"});
        files.add(new String[]{"ym_app.bin", DATA + "/ym_app.tar.gz"});

        AdbClient cur = pushAssetsResilient(ip, adb, expectedBoot, files, progress, 8, 47);

        log.log("Передача манифеста прошивки");
        cur = runWithPushReconnect(ip, cur, expectedBoot, client -> {
            pushText(client, "firmware/manifest.json", TMP + "/firmware_manifest.json", null, null);
            AdbClient.ShellResult v = client.shell(
                    "sha256sum " + DATA + "/openstationd | cut -d' ' -f1", 60);
            if (!v.stdout.contains(HASH_DAEMON)) {
                throw new IOException("openstationd на станции повреждён: " + v.stdout.trim());
            }
        });
        log.log("openstationd доставлен, SHA-256 подтверждён");
        return cur;
    }

    private AdbClient pushScripts(String ip, AdbClient adb, String expectedBoot) throws Exception {
        log.log("Передача скриптов установки и компонентов автозагрузки");
        String ymSha = sha256Asset("ym_app.bin");
        byte[] osBoot = readAsset("boot/os-boot");
        if (!HASH_OS_BOOT.equals(sha256(osBoot))) {
            throw new IOException("Повреждён встроенный boot/os-boot");
        }
        byte[] permissive = readAsset("exploit/permissive");
        if (!HASH_PERMISSIVE.equals(sha256(permissive))) {
            throw new IOException("Повреждён встроенный exploit/permissive");
        }
        byte[] phase1 = readAsset("scripts/phase1.sh");
        byte[] phase2 = readAsset("scripts/phase2.sh");
        byte[] rcBlock = readAsset("scripts/rc_block.sh");
        byte[] phase1Bytes = new String(phase1, "UTF-8")
                .replace("\r\n", "\n")
                .replace("\r", "")
                .replace("__YM_APP_SHA__", ymSha)
                .replace("__OS_BOOT_SHA__", HASH_OS_BOOT)
                .replace("__PERM_SHA__", HASH_PERMISSIVE)
                .getBytes("UTF-8");
        String adbPub = crypto.publicKeyString();
        final byte[] adbKeyBytes = (adbPub != null && !adbPub.isEmpty())
                ? (adbPub + "\n").getBytes("UTF-8") : null;
        final String p1Hash = sha256(phase1Bytes);
        final String p2Hash = sha256(phase2);
        final String rcHash = sha256(rcBlock);
        final String adbKeyHash = adbKeyBytes == null ? null : sha256(adbKeyBytes);
        return runWithPushReconnect(ip, adb, expectedBoot, client -> {
            client.pushBytes(phase1Bytes, TMP + "/os_phase1.sh", null);
            client.pushBytes(phase2, TMP + "/os_phase2.sh", null);
            client.pushBytes(rcBlock, TMP + "/os_rc_block.sh", null);
            // phase1.sh возвращает этот ключ в /data/misc/adb/adb_keys перед перезапуском
            // system_server: adbd читает список ключей только при старте сервиса, и прогон
            // 01:25 закончился запросом авторизации ADB уже после старта фазы 1.
            if (adbKeyBytes != null) {
                client.pushBytes(adbKeyBytes, TMP + "/os_adb_key.txt", null);
            } else {
                log.log("ВНИМАНИЕ: публичный ключ ADB пуст — phase 1 не сможет вернуть его на станции");
            }
            client.pushBytes(osBoot, TMP + "/os_boot", null);
            client.pushBytes(permissive, TMP + "/os_permissive", null);
            AdbClient.ShellResult r = client.shell(
                    "chmod 755 " + TMP + "/os_phase1.sh " + TMP + "/os_phase2.sh "
                            + TMP + "/os_rc_block.sh " + TMP + "/os_boot " + TMP + "/os_permissive; "
                            + "chmod 644 " + TMP + "/os_adb_key.txt 2>/dev/null || true; "
                            + "echo P1=$(sha256sum " + TMP + "/os_phase1.sh | cut -d' ' -f1); "
                            + "echo P2=$(sha256sum " + TMP + "/os_phase2.sh | cut -d' ' -f1); "
                            + "echo RB=$(sha256sum " + TMP + "/os_rc_block.sh | cut -d' ' -f1); "
                            + "echo OB=$(sha256sum " + TMP + "/os_boot | cut -d' ' -f1); "
                            + "echo OP=$(sha256sum " + TMP + "/os_permissive | cut -d' ' -f1); "
                            + "test -s " + TMP + "/os_adb_key.txt && echo AK=$(sha256sum "
                            + TMP + "/os_adb_key.txt | cut -d' ' -f1) || echo AKF=0", 60);
            if (!r.ok() || !r.stdout.contains("P1=" + p1Hash)
                    || !r.stdout.contains("P2=" + p2Hash)
                    || !r.stdout.contains("RB=" + rcHash)
                    || !r.stdout.contains("OB=" + HASH_OS_BOOT)
                    || !r.stdout.contains("OP=" + HASH_PERMISSIVE)) {
                throw new IOException("Ошибка подготовки скриптов/boot-компонентов (SHA-256 не совпал): "
                        + (r.stderr + " " + r.stdout).trim());
            }
            if (adbKeyBytes == null) {
                // No key was generated; phase 1 will warn and keep the existing key.
            } else if (!r.stdout.contains("AK=" + adbKeyHash)) {
                throw new IOException("Публичный ключ ADB не доставлен на станцию (os_adb_key.txt)");
            }
        });
    }

    private AdbClient pushPhase2Files(String ip, AdbClient adb2, String expectedBoot) throws Exception {
        log.log("Передача APK (IME и лаунчер)");
        List<String[]> apks = new ArrayList<>();
        apks.add(new String[]{"firmware/OpenStationIME.apk", TMP + "/OpenStationIME.apk"});
        apks.add(new String[]{"firmware/OpenStationLauncher.apk", TMP + "/OpenStationLauncher.apk"});
        AdbClient cur = pushAssetsResilient(ip, adb2, expectedBoot, apks, null, 0, 0);
        final byte[] p2 = readAsset("scripts/phase2.sh");
        final String p2Hash = sha256(p2);
        // The script is read by /system/bin/sh, so no separate chmod shell is needed.
        return runWithPushReconnect(ip, cur, expectedBoot, client -> {
            client.pushBytes(p2, TMP + "/os_phase2.sh", null);
            AdbClient.ShellResult r = client.shell(
                    "sha256sum " + TMP + "/os_phase2.sh | cut -d' ' -f1", 30);
            if (!r.ok() || !r.stdout.contains(p2Hash)) {
                throw new IOException("os_phase2.sh на станции повреждён после передачи");
            }
        });
    }

    private interface AdbAction {
        void run(AdbClient client) throws Exception;
    }

    private AdbClient pushAssetsResilient(String ip, AdbClient initialAdb, String expectedBoot,
                                            List<String[]> files,
                                            Progress progress, int basePct, int spanPct)
            throws Exception {
        int count = files.size();
        long[] lengths = new long[count];
        String[] hashes = new String[count];
        long grandTotal = 0;
        for (int i = 0; i < count; i++) {
            lengths[i] = assetLength(files.get(i)[0]);
            hashes[i] = sha256Asset(files.get(i)[0]);
            grandTotal += lengths[i];
        }

        AdbClient cur = initialAdb;
        try {
            if (cur == null || !cur.isAlive()) {
                closeQuietly(cur);
                cur = connectPushClient(ip, expectedBoot);
            }
            Map<String, String> remoteHashes = queryRemoteSha256s(cur, files);
            int attempt = 1;
            while (true) {
                if (cancelled.get()) {
                    throw new IOException("Отменено");
                }
                long committed = 0;
                for (int i = 0; i < count; i++) {
                    String expected = hashes[i];
                    String actual = remoteHashes.get(files.get(i)[1]);
                    if (expected.equalsIgnoreCase(actual)) {
                        committed += lengths[i];
                    }
                }
                final long totalForBar = Math.max(1L, grandTotal);
                boolean interruptedByIo = false;
                for (int i = 0; i < count; i++) {
                    if (cancelled.get()) {
                        throw new IOException("Отменено");
                    }
                    String asset = files.get(i)[0];
                    String remotePath = files.get(i)[1];
                    String name = remotePath.substring(remotePath.lastIndexOf('/') + 1);
                    if (hashes[i].equalsIgnoreCase(remoteHashes.get(remotePath))) {
                        log.log("Файл " + name + " уже доставлен (SHA-256 совпадает) — пропуск");
                        if (progress != null) {
                            int pct = basePct + (int) (spanPct * committed / totalForBar);
                            progress.progress(Math.min(54, pct), "Проверка: " + name);
                        }
                        continue;
                    }
                    final long baseBytes = committed;
                    final long fileLen = lengths[i];
                    log.log("Передача " + name + " (" + mb(fileLen) + ")");
                    try (InputStream in = context.getAssets().open(asset)) {
                        cur.pushStream(in, fileLen, remotePath, (done, ignored) -> {
                            if (progress != null) {
                                int pct = basePct + (int) (spanPct * (baseBytes + done) / totalForBar);
                                progress.progress(Math.min(54, pct), "Передача: " + name);
                            }
                        });
                        remoteHashes.put(remotePath, hashes[i]);
                        committed += fileLen;
                    } catch (IOException e) {
                        if (e instanceof AdbClient.SyncFailureException) {
                            throw e;
                        }
                        if (cancelled.get() || attempt >= PUSH_MAX_ATTEMPTS) {
                            throw e;
                        }
                        int delayMs = pushRetryDelayMs(attempt);
                        log.log("Сбой передачи " + name + ": " + brief(e)
                                + " — переподключение ADB (" + attempt + "/" + (PUSH_MAX_ATTEMPTS - 1)
                                + ") через " + (delayMs / 1000.0) + " с…");
                        attempt++;
                        closeQuietly(cur);
                        cur = null;
                        sleepInterruptibly(delayMs);
                        // Keep trying while the guard re-arms adbd: one failed 45 s
                        // connect window must not end the run (04:34: the station
                        // stayed reachable, adbd did not come back within 45 s, and
                        // the single reconnect throw aborted the whole install).
                        while (cur == null) {
                            try {
                                cur = connectPushClient(ip, expectedBoot);
                            } catch (StationRebootedException sre) {
                                throw sre;
                            } catch (Exception ce) {
                                if (cancelled.get() || attempt >= PUSH_MAX_ATTEMPTS) {
                                    throw ce;
                                }
                                log.log("ADB всё ещё недоступен (" + attempt + "/"
                                        + (PUSH_MAX_ATTEMPTS - 1) + "): " + brief(ce));
                                attempt++;
                                sleepInterruptibly(pushRetryDelayMs(attempt));
                            }
                        }
                        remoteHashes = queryRemoteSha256s(cur, files);
                        interruptedByIo = true;
                        break;
                    }
                }
                if (!interruptedByIo) {
                    // Never report a delivered payload from a locally assumed hash: ask
                    // the station to hash every file after the last byte landed.
                    Map<String, String> verified = queryRemoteSha256sStrict(cur, files);
                    for (int i = 0; i < count; i++) {
                        if (!hashes[i].equalsIgnoreCase(verified.get(files.get(i)[1]))) {
                            throw new IOException("Файл " + files.get(i)[1]
                                    + " на станции повреждён после передачи (SHA-256 не совпал)");
                        }
                    }
                    return cur;
                }
            }
        } catch (Throwable t) {
            if (cur != null && cur != initialAdb) {
                closeQuietly(cur);
            }
            throw t;
        }
    }

    private AdbClient runWithPushReconnect(String ip, AdbClient initialAdb, String expectedBoot,
                                            AdbAction action) throws Exception {
        AdbClient cur = initialAdb;
        for (int attempt = 1; ; attempt++) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            try {
                if (cur == null || !cur.isAlive()) {
                    closeQuietly(cur);
                    cur = connectPushClient(ip, expectedBoot);
                }
                action.run(cur);
                return cur;
            } catch (StationRebootedException e) {
                if (cur != null && cur != initialAdb) {
                    closeQuietly(cur);
                }
                throw e;
            } catch (IOException e) {
                if (e instanceof AdbClient.SyncFailureException) {
                    if (cur != null && cur != initialAdb) {
                        closeQuietly(cur);
                    }
                    throw e;
                }
                if (cancelled.get() || attempt >= PUSH_MAX_ATTEMPTS) {
                    if (cur != null && cur != initialAdb) {
                        closeQuietly(cur);
                    }
                    throw e;
                }
                int delayMs = pushRetryDelayMs(attempt);
                log.log("Сбой ADB-операции: " + brief(e) + " — повтор ("
                        + attempt + "/" + (PUSH_MAX_ATTEMPTS - 1) + ")…");
                closeQuietly(cur);
                cur = null;
                sleepInterruptibly(delayMs);
            } catch (Throwable t) {
                if (cur != null && cur != initialAdb) {
                    closeQuietly(cur);
                }
                if (t instanceof Exception) {
                    throw (Exception) t;
                }
                if (t instanceof Error) {
                    throw (Error) t;
                }
                throw new IOException("ADB-операция прервана: " + t);
            }
        }
    }

    /** The station rebooted mid-run: continuing would apply the step to the wrong boot. */
    static final class StationRebootedException extends IOException {
        StationRebootedException(String message) {
            super(message);
        }
    }

    /**
     * Reconnects the push channel and proves the station is still the same boot.
     * The 45 s budget matters: the adbd guard re-arms a stopped adbd in ~3-6 s, but
     * an init stop/start window (phase 1) can hold it down longer. Gate 25 gave up
     * after nine seconds of ECONNREFUSED while the station itself was healthy —
     * that early abort is exactly what this loop removes.
     */
    private AdbClient connectPushClient(String ip, String expectedBoot) throws Exception {
        long deadline = System.currentTimeMillis() + 45_000;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) {
                throw new IOException("Отменено");
            }
            AdbClient cand = null;
            try {
                cand = AdbClient.connect(ip, PORT, crypto, log::log, 6000, 20_000);
                String nowBoot = cand.shell(
                        "cat /proc/sys/kernel/random/boot_id 2>/dev/null", 15).stdout.trim();
                if (expectedBoot != null && !expectedBoot.isEmpty()) {
                    if (nowBoot.isEmpty()) {
                        throw new IOException("ADB: не удалось прочитать boot_id станции");
                    }
                    if (!expectedBoot.equals(nowBoot)) {
                        throw new StationRebootedException("Станция перезагрузилась во время установки "
                                + "(boot_id " + expectedBoot + " → " + nowBoot + "). Установка остановлена; "
                                + "запустите её заново: доставленные файлы сверяются по SHA-256 и "
                                + "не передаются повторно.");
                    }
                }
                return cand;
            } catch (StationRebootedException e) {
                closeQuietly(cand);
                throw e;
            } catch (Exception e) {
                closeQuietly(cand);
                last = e;
                sleepInterruptibly(2000);
            }
        }
        throw last != null ? last : new IOException("Не удалось подключиться к ADB на " + ip);
    }

    private Map<String, String> queryRemoteSha256s(AdbClient adb, List<String[]> files) {
        StringBuilder cmd = new StringBuilder();
        for (String[] f : files) {
            cmd.append("[ -f ").append(f[1]).append(" ] && sha256sum ").append(f[1]).append("; ");
        }
        try {
            AdbClient.ShellResult r = adb.shell(cmd.toString(), 60);
            return parseSha256Lines(r.stdout);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    static Map<String, String> parseSha256Lines(String stdout) {
        Map<String, String> out = new LinkedHashMap<>();
        if (stdout == null || stdout.isEmpty()) {
            return out;
        }
        for (String raw : stdout.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            int sp = -1;
            for (int i = 0; i < line.length(); i++) {
                if (Character.isWhitespace(line.charAt(i))) {
                    sp = i;
                    break;
                }
            }
            if (sp == 64 && sp + 1 < line.length()) {
                String hash = line.substring(0, 64).toLowerCase(Locale.ROOT);
                String path = line.substring(sp).trim();
                if (!path.isEmpty() && hash.matches("[0-9a-f]{64}")) {
                    out.put(path, hash);
                }
            }
        }
        return out;
    }

    private Map<String, String> queryRemoteSha256sStrict(AdbClient adb, List<String[]> files)
            throws IOException {
        StringBuilder cmd = new StringBuilder();
        for (String[] f : files) {
            cmd.append("[ -f ").append(f[1]).append(" ] && sha256sum ")
                    .append(f[1]).append("; ");
        }
        AdbClient.ShellResult r;
        try {
            r = adb.shell(cmd.toString(), 60);
        } catch (Exception e) {
            throw new IOException("Не удалось проверить SHA-256 на станции: " + brief(e), e);
        }
        if (r == null || !r.ok()) {
            throw new IOException("sha256sum на станции завершился ошибкой: "
                    + (r == null ? "нет ответа" : (r.stderr + " " + r.stdout).trim()));
        }
        return parseSha256Lines(r.stdout);
    }

    static int pushRetryDelayMs(int attempt) {
        if (attempt <= 0) {
            return 0;
        }
        int idx = Math.min(attempt - 1, PUSH_RETRY_DELAYS_MS.length - 1);
        return PUSH_RETRY_DELAYS_MS[idx];
    }

    private static boolean bridgeAlive(RootBridge bridge) {
        try {
            String out = bridge.exec("echo AB_BRIDGE_ALIVE", 5_000);
            return out != null && out.contains("AB_BRIDGE_ALIVE");
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasActiveRootChannel(AdbClient adb) {
        try {
            AdbClient.ShellResult ps = adb.shell("ps -A -o PID,NAME 2>/dev/null || ps", 15);
            return isActiveRootChannelOutput(ps.stdout);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean confirmNoActiveRootChannel(String ip) {
        AdbClient check = null;
        try {
            sleepInterruptibly(400);
            check = AdbClient.connect(ip, PORT, crypto, log::log, 4000, 15_000);
            AdbClient.ShellResult ps = check.shell("ps -A -o PID,NAME 2>/dev/null || ps", 15);
            if (!ps.ok() && ps.stdout.trim().isEmpty()) {
                return false;
            }
            return !isActiveRootChannelOutput(ps.stdout);
        } catch (Exception e) {
            return false;
        } finally {
            closeQuietly(check);
        }
    }

    static boolean isActiveRootChannelOutput(String psStdout) {
        if (psStdout == null || psStdout.isEmpty()) {
            return false;
        }
        Set<String> targets = new HashSet<>(Arrays.asList(
                "root-bridge", "esc-bridge", "esc36449", "cve36449"));
        for (String raw : psStdout.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] cols = line.split("\\s+");
            String name = cols[cols.length - 1];
            int slash = name.lastIndexOf('/');
            if (slash >= 0) {
                name = name.substring(slash + 1);
            }
            if (targets.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private void sleepInterruptibly(long ms) throws InterruptedException {
        if (ms <= 0) {
            return;
        }
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        while (true) {
            if (cancelled.get()) {
                throw new InterruptedException("Отменено");
            }
            long remMs = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
            if (remMs <= 0) {
                return;
            }
            Thread.sleep(Math.min(250L, remMs));
        }
    }

    private static void closeQuietly(AdbClient client) {
        if (client != null) {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // Asset helpers
    // ------------------------------------------------------------------

    private final Map<String, Long> assetSizes = new java.util.HashMap<>();

    private long assetLength(String path) throws IOException {
        Long cached = assetSizes.get(path);
        if (cached != null) {
            return cached;
        }
        try (InputStream in = context.getAssets().open(path)) {
            long total = 0;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
            }
            assetSizes.put(path, total);
            return total;
        }
    }

    private byte[] readAsset(String path) throws IOException {
        try (InputStream in = context.getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private void pushText(AdbClient adb, String asset, String remote,
                          String find, String replace) throws Exception {
        byte[] data = readAsset(asset);
        if (find != null) {
            data = new String(data, "UTF-8").replace(find, replace).getBytes("UTF-8");
        }
        adb.pushBytes(data, remote, null);
    }

    private String sha256Asset(String path) throws Exception {
        try (InputStream in = context.getAssets().open(path)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return hex(md.digest());
        }
    }

    private static String sha256(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private String safeShell(AdbClient adb, String command) {
        try {
            return adb.shell(command, 15).stdout;
        } catch (Exception e) {
            return "";
        }
    }

    private void logPhaseTail(AdbClient adb, String inline) {
        try {
            String tail = inline;
            if (tail == null || tail.trim().isEmpty()) {
                tail = adb.shell("tail -n 60 " + DATA + "/install-phase1.log 2>/dev/null", 20).stdout;
            }
            if (tail != null && !tail.trim().isEmpty()) {
                log.log("---- журнал фазы 1 ----");
                log.log(sanitize(tail));
                log.log("------------------------");
            }
        } catch (Exception e) {
            log.log("Журнал фазы 1 недоступен: " + brief(e));
        }
    }

    /**
     * Read-only snapshot when phase 2 fails without the daemon. The cold-boot chain
     * lives outside the app (openstation.rc -> os-boot -> rc_block.sh); these lines
     * tell whether os-boot is still flipping SELinux, failed, or the daemon exited.
     */
    static String phase2DiagnosticsCommand() {
        return "echo ENF=$(getenforce 2>/dev/null); "
                + "echo BOOT=$(getprop sys.boot_completed 2>/dev/null); "
                + "echo OSBOOT_PID=$(pidof os-boot 2>/dev/null); "
                + "echo DAEMON_PID=$(pidof openstationd 2>/dev/null); "
                + "echo --- files ---; "
                + "ls -ldZ /odm/etc/init /data/local/openstation /data/local/tmp 2>&1; "
                + "ls -lZ /odm/bin/os-boot /odm/bin/permissive /odm/etc/init/openstation.rc "
                + "/odm/etc/init/openstation_adb.rc /odm/etc/init/openstation_probe.rc "
                + DATA + "/os_boot.sh " + DATA + "/rc_block.sh " + DATA + "/os_probe.sh "
                + DATA + "/openstationd "
                + "/data/local/tmp/os-boot.log /data/local/tmp/os_probe.log 2>&1; "
                + "echo --- openstation.rc ---; cat /odm/etc/init/openstation.rc 2>&1; "
                + "echo --- openstation_adb.rc ---; cat /odm/etc/init/openstation_adb.rc 2>&1; "
                + "echo --- openstation_probe.rc ---; cat /odm/etc/init/openstation_probe.rc 2>&1; "
                + "echo --- probe ---; cat /data/local/tmp/os_probe.log 2>&1; "
                + "echo --- early os-boot.log ---; tail -n 30 /data/local/tmp/os-boot.log 2>/dev/null; "
                + "echo --- os-boot.log ---; tail -n 12 " + DATA + "/os-boot.log 2>/dev/null; "
                + "echo --- boot.log ---; tail -n 15 " + DATA + "/boot.log 2>/dev/null; "
                + "echo --- ps ---; ps -ef 2>/dev/null | grep -E 'os-boot|openstationd' | grep -v grep; "
                + "echo --- logcat ---; logcat -d -t 400 2>/dev/null "
                + "| grep -Ei 'os-boot|openstationd|permissive|avc: denied' | tail -n 20; "
                + "echo --- init logcat ---; logcat -d -b all -t 2000 2>/dev/null "
                + "| grep -Ei 'osboot|os-boot|openstation|invalid service|Cannot find|Could not start|avc: denied' "
                + "| tail -n 60; "
                + "echo --- dmesg ---; dmesg 2>/dev/null "
                + "| grep -Ei 'osboot|os-boot|openstation|invalid service|init:.*(Parsing|starting service)|avc: denied' "
                + "| tail -n 40; "
                + "echo --- end ---";
    }

    private void logPhase2Diagnostics(AdbClient adb) {
        try {
            String cmd = phase2DiagnosticsCommand();
            String out = sanitize(adb.shell(cmd, 20).stdout);
            if (!out.trim().isEmpty()) {
                log.log("---- диагностика фазы 2 ----");
                log.log(out);
                log.log("----------------------------");
            }
        } catch (Exception e) {
            log.log("Диагностика фазы 2 недоступна: " + brief(e));
        }
    }

    static String brief(Throwable e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m;
    }

    static String sanitize(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\r", "").replaceAll("\u001b\\[[0-9;]*m", "");
    }

    static String lastLines(String text, int count) {
        if (text == null) {
            return "";
        }
        String[] lines = sanitize(text).split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, lines.length - count); i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) {
                sb.append(lines[i].trim()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f МБ", bytes / 1048576.0);
    }
}
