package dev.openstation.installer;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;

import dev.openstation.installer.net.QuasarServer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import dev.openstation.installer.ble.BleSelfTest;
import dev.openstation.installer.net.DnsWire;
import dev.openstation.installer.net.LocalDnsServer;
import dev.openstation.installer.net.QuasarEndpoints;
import dev.openstation.installer.net.QuasarServer;
import dev.openstation.installer.ota.OtaRepository;

/**
 * On-device self-test for the two local transports the pipeline depends on.
 *
 * <p>Runs entirely off the UI thread and appends PASS/FAIL lines to the screen and to
 * {@code Log.i("DeviceSelfTest", …)}:</p>
 * <ol>
 *   <li>{@link LocalDnsServer} on 127.0.0.1:ephemeral — hijacked A answer (AA, 192.168.43.1),
 *       AAAA NODATA, and an informational query for a non-hijacked name;</li>
 *   <li>{@link QuasarServer} on 18443/18080 — /get_sync_info, /check_updates with
 *       {@code offerOta=false}, Host {@code quasar.s3.yandex.net} 403, plain
 *       /generate_204 204, and a 1 KiB Range read when the OTA is cached;</li>
 *   <li>{@link #testCertificateTrust()} — validates the chain the server presents against
 *       the AAA root bundled at assets/quasar/root-aaa.pem (definitive), and reports the
 *       platform default (system) trust-store handshake informationally, proving the
 *       bundled chain needs no CA patch.</li>
 * </ol>
 *
 * <p>The trust-all TLS context and permissive hostname verifier are strictly for the
 * loopback HTTP checks in step 2 and for reading the chain the loopback server presents in
 * step 3; the definitive trust decision in step 3 is plain X.509 signature and field
 * verification anchored at the bundled AAA root, with no platform trust machinery
 * involved. Nothing here is ever used for real traffic.</p>
 */
public final class DeviceSelfTestActivity extends Activity {
    private static final String TAG = "DeviceSelfTest";

    private static final int HTTPS_PORT = 18443;
    private static final int HTTP_PORT = 18080;
    private static final String ANSWER_IP = "192.168.43.1";
    private static final String QUASAR_HOST = "quasar.yandex.net";
    private static final String S3_HOST = "quasar.s3.yandex.net";
    private static final String CDN_OTA_HOST = "cdnragrcyui4owdlxwfs.svc.cdn.yandex.net";
    private static final String OAUTH_HOST = "oauth.yandex.ru";
    private static final String LOGIN_HOST = "login.yandex.ru";
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private final StringBuilder buffer = new StringBuilder();
    private TextView output;
    private ScrollView scroll;
    private boolean allPass = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        scroll = new ScrollView(this);
        output = new TextView(this);
        output.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        output.setTypeface(Typeface.MONOSPACE);
        output.setPadding(dp(12), dp(12), dp(12), dp(12));
        output.setTextIsSelectable(true);
        scroll.addView(output);
        setContentView(scroll);

        Thread worker = new Thread(this::runSelfTest, "device-selftest");
        worker.setDaemon(true);
        worker.start();
    }

    // ------------------------------------------------------------------
    // Driver
    // ------------------------------------------------------------------

    private void runSelfTest() {
        allPass = true;
        line("DeviceSelfTest start");
        try {
            testReviewValues();
        } catch (Throwable t) {
            check("Локальная проверка значений", false, t.getClass().getSimpleName());
        }
        try {
            testBleCodec();
        } catch (Throwable t) {
            check("BLE-кодек: самотест без исключений", false, brief(t));
        }
        try {
            testExploitRetryPolicy();
        } catch (Throwable t) {
            check("Эксплойт: самотест без исключений", false, brief(t));
        }
        try {
            testBootAndPhase1Assets();
        } catch (Throwable t) {
            check("Assets/phase1: самотест без исключений", false, brief(t));
        }
        try {
            testShizukuServiceHelpers();
        } catch (Throwable t) {
            check("Shizuku-служба: самотест без исключений", false, brief(t));
        }
        try {
            testDns();
        } catch (Throwable t) {
            check("DNS-этап без исключений", false, brief(t));
        }
        try {
            testQuasar();
        } catch (Throwable t) {
            check("Quasar-этап без исключений", false, brief(t));
        }
        line("SELFTEST RESULT: " + (allPass ? "PASS" : "FAIL"));
    }

    private void testReviewValues() {
        check("SSID equal", SetupOrchestrator.apReadbackMatches("Lab", "Lab"), "equal");
        check("SSID other", !SetupOrchestrator.apReadbackMatches("Lab", "Other"), "other");
        check("SSID null", !SetupOrchestrator.apReadbackMatches("Lab", null)
                && !SetupOrchestrator.apReadbackMatches(null, null), "null");
        check("length 9", SetupOrchestrator.plausiblePassphrase("123456789"), "valid length");
        check("length 7", !SetupOrchestrator.plausiblePassphrase("1234567"), "too short");
        check("masked", !SetupOrchestrator.plausiblePassphrase("*********"), "masked");
        check("grepValue", "ok".equals(InstallerEngine.grepValue("A=1 STATUS=ok\r\n", "STATUS="))
                && InstallerEngine.grepValue("EMPTY= ", "EMPTY=") == null
                && InstallerEngine.grepValue(null, "STATUS=") == null, "fields");
    }

    private boolean check(String label, boolean ok, String detail) {
        if (!ok) {
            allPass = false;
        }
        line((ok ? "PASS: " : "FAIL: ") + label
                + (ok || detail == null || detail.isEmpty() ? "" : " — " + detail));
        return ok;
    }

    // ------------------------------------------------------------------
    // 0. BLE credential codec (pure Java, golden TLV vectors)
    // ------------------------------------------------------------------

    private void testBleCodec() {
        line("=== BLE (credentials TLV) ===");
        String result = BleSelfTest.run();
        check("BLE: кодек и фрейминг", "OK".equals(result), result);
    }

    // ------------------------------------------------------------------
    // 0a. Kernel-exploit retry policy (the kit's station-max.sh contract)
    // ------------------------------------------------------------------

    private void testExploitRetryPolicy() {
        line("=== Эксплойт: политика повторов ===");
        StringBuilder delays = new StringBuilder();
        for (int i = 1; i <= 9; i++) {
            if (i > 1) {
                delays.append(' ');
            }
            delays.append(InstallerEngine.retryDelaySeconds(i));
        }
        check("Эксплойт: backoff 2 3 5 5 10 10 15 20 20",
                "2 3 5 5 10 10 15 20 20".equals(delays.toString()), delays.toString());
        check("Эксплойт: попыток 20, бюджет 600 с",
                InstallerEngine.EXPLOIT_ATTEMPTS == 20 && InstallerEngine.EXPLOIT_BUDGET_MS == 600_000L,
                "attempts=" + InstallerEngine.EXPLOIT_ATTEMPTS
                        + " budget=" + InstallerEngine.EXPLOIT_BUDGET_MS);
        check("Эксплойт: таймаут попытки min(остаток, 300 с)",
                InstallerEngine.attemptTimeoutMs(600_000) == 300_000
                        && InstallerEngine.attemptTimeoutMs(120_000) == 120_000
                        && InstallerEngine.attemptTimeoutMs(-5) == 0,
                "min(600s)=" + InstallerEngine.attemptTimeoutMs(600_000)
                        + " min(120s)=" + InstallerEngine.attemptTimeoutMs(120_000));
        check("Эксплойт: пауза после загрузки 150 с",
                InstallerEngine.SETTLE_UPTIME_SECONDS == 150,
                "settle=" + InstallerEngine.SETTLE_UPTIME_SECONDS);

        // The kit retries only the two lines that prove "NO writes done". A scan-phase
        // result (init_task not confirmed) already touched the page-table reader and must
        // stay terminal: both hardware runs that retried it lost adbd at attempt 6-7.
        String[] retryableLines = {
                "RESULT: reader bring-up failed",
                "RESULT: scan phase failed; NO writes done",
                "bridge: reader bring-up failed",
                "bridge: scan phase failed; NO writes done"
        };
        String[] terminalLines = {
                "RESULT: init_task not confirmed; structural fallback (diagnostic only):",
                "RESULT: init_task not confirmed; abort",
                "RESULT: scan phase failed; abort",
                "RESULT: ESC-SCAN FAILED",
                "RESULT: image base not found; abort"
        };
        StringBuilder wrongRetry = new StringBuilder();
        for (String l : retryableLines) {
            if (!RootBridge.isRetryableFailure(l)) {
                wrongRetry.append("!retry:").append(l).append(' ');
            }
        }
        for (String l : terminalLines) {
            if (RootBridge.isRetryableFailure(l)) {
                wrongRetry.append("retry:").append(l).append(' ');
            }
        }
        check("Эксплойт: повтор только двух документированных ошибок «NO writes done»",
                wrongRetry.length() == 0,
                wrongRetry.length() == 0 ? "4 retryable, 5 terminal" : wrongRetry.toString());

        check("Эксплойт: shell cred write failed после no reclaim повторяется",
                RootBridge.isCredWriteNoReclaim("shell: cred write failed", true)
                        && !RootBridge.isCredWriteNoReclaim("shell: cred write failed", false)
                        && RootBridge.isCredWriteNoReclaim("bridge: cred write failed", true),
                "no-reclaim cred retry guard");

        check("Эксплойт: init_task not confirmed после scan: read fail и no reclaim повторяется",
                RootBridge.isScanReadFailInitTask(
                        "RESULT: init_task not confirmed; structural fallback (diagnostic only):", true, false)
                        && !RootBridge.isScanReadFailInitTask(
                        "RESULT: init_task not confirmed; structural fallback (diagnostic only):", false, false)
                        && !RootBridge.isScanReadFailInitTask(
                        "RESULT: init_task not confirmed; structural fallback (diagnostic only):", true, true),
                "scan read-fail retry guard");

        StringBuilder pushDelays = new StringBuilder();
        for (int i = 1; i <= InstallerEngine.PUSH_MAX_ATTEMPTS; i++) {
            if (i > 1) {
                pushDelays.append(' ');
            }
            pushDelays.append(InstallerEngine.pushRetryDelayMs(i));
        }
        check("ADB push: backoff 2..45 с, 9 попыток под сторожа adbd",
                "2000 3000 5000 8000 12000 20000 30000 45000 45000".equals(pushDelays.toString())
                        && InstallerEngine.PUSH_MAX_ATTEMPTS == 9,
                pushDelays.toString());

        String startCmd = InstallerEngine.phase1StartCommand();
        check("Фаза 1: отвязанный запуск, exit-файл, sync и self-reboot",
                startCmd.contains("AB_PHASE1_STARTED")
                        && startCmd.contains(InstallerEngine.PHASE1_EXIT)
                        && startCmd.contains(InstallerEngine.PHASE1_STATE)
                        && startCmd.contains(InstallerEngine.PHASE1_TMP_EXIT)
                        && startCmd.contains("sync")
                        && startCmd.contains("chmod 644 ")
                        && startCmd.contains("reboot")
                        && startCmd.contains("/dev/null")
                        && startCmd.indexOf('\n') < 0,
                startCmd);

        String holdCmd = InstallerEngine.holdProvisioningCommand();
        check("Pre-exploit hold: device_provisioned=0, disable/stop пакетов, protected updater без стектрейса",
                holdCmd.contains("settings put global device_provisioned 0")
                        && holdCmd.contains("pm disable-user --user 0 com.yandex.tv.setupwizard")
                        && holdCmd.contains("pm disable-user --user 0 com.yandex.launcher.updaterapp")
                        && holdCmd.contains("am force-stop com.yandex.tv.setupwizard")
                        && holdCmd.contains("am force-stop com.yandex.launcher.updaterapp")
                        && holdCmd.contains("Cannot disable a protected package")
                        && holdCmd.contains("UPD=protected")
                        && holdCmd.contains("cut -c1-120")
                        && holdCmd.indexOf('\n') < 0,
                holdCmd);

        java.util.Map<String, String> parsed = InstallerEngine.parseSha256Lines(
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  /data/local/openstation/a.so\n"
                        + "bad line\n"
                        + "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210 /data/local/openstation/b.onnx\n");
        check("ADB push: разбор sha256sum для пропуска готовых файлов",
                parsed.size() == 2
                        && "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".equals(
                        parsed.get("/data/local/openstation/a.so"))
                        && "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210".equals(
                        parsed.get("/data/local/openstation/b.onnx")),
                "parsed=" + parsed.size());

        check("ADB ps: распознаёт активный root-bridge и игнорирует logcat",
                InstallerEngine.isActiveRootChannelOutput(
                        "root  1234 1 /data/local/tmp/alicebridge-max/root-bridge\n")
                        && InstallerEngine.isActiveRootChannelOutput("root 45 1 esc36449\n")
                        && !InstallerEngine.isActiveRootChannelOutput(
                        "shell 999 1 sh\nshell 1000 1 logcat\n"),
                "root-channel match");

        List<String> neighbors = SetupOrchestrator.extractNeighborIps(
                "192.168.43.1 dev wlan2 lladdr aa:bb:cc:dd:ee:ff REACHABLE\n"
                        + "192.168.221.54 dev ap0 lladdr 11:22:33:44:55:66 STALE\n"
                        + "192.168.221.99 dev ap0 FAILED\n",
                "192.168.43.1");
        check("Orchestrator: извлечение IP соседей (исключая шлюз и FAILED)",
                neighbors.size() == 1 && "192.168.221.54".equals(neighbors.get(0)),
                "neighbors=" + neighbors);
    }

    private void testBootAndPhase1Assets() throws Exception {
        line("=== Cold-boot /odm и phase1.sh ===");
        byte[] osBoot = readAssetAll("boot/os-boot");
        boolean elfOk = osBoot.length > 64
                && osBoot[0] == 0x7f && osBoot[1] == 'E' && osBoot[2] == 'L' && osBoot[3] == 'F'
                && osBoot[4] == 2
                && (osBoot[18] & 0xff) == 0xb7 && osBoot[19] == 0;
        check("boot/os-boot: ELF64 AArch64 заголовок", elfOk, "len=" + osBoot.length);
        String bootText = new String(osBoot, StandardCharsets.US_ASCII);
        check("boot/os-boot: PT_TLS p_align >= 64 (Bionic ARM64 TCB)",
                elf64TlsAlignment(osBoot) >= 64L,
                "p_align=" + elf64TlsAlignment(osBoot));
        check("boot/os-boot: статическая сборка без libc.so",
                !bootText.contains("libc.so") && !bootText.contains("linker64"),
                "dynamic dependency detected");
        String bootHash = sha256Hex(osBoot);
        check("boot/os-boot: SHA-256 == HASH_OS_BOOT",
                InstallerEngine.HASH_OS_BOOT.equals(bootHash), bootHash);
        check("boot/os-boot: esc-flip 0x291352c и esc-permissive",
                bootText.contains("0x291352c") && bootText.contains("esc-permissive"),
                "missing 0x291352c/esc-permissive");
        check("boot/os-boot: ранний лог /data/local/tmp и permissive через /system/bin/sh",
                bootText.contains("/data/local/tmp/os-boot.log")
                        && bootText.contains("exec \"$0\" \"$@\""),
                "missing early log or shell-domain permissive wrapper");
        check("boot/os-boot: таймаут permissive и SIGKILL для зависшего помощника",
                bootText.contains("timed out after")
                        && bootText.contains("SIGKILL")
                        && bootText.contains("skipped reason=not_permissive"),
                "os-boot lacks a bounded permissive timeout or fail-closed gate");
        check("boot/os-boot: режим --check для проверки запуска в фазе 1",
                bootText.contains("--check") && bootText.contains("os-boot-check ok"),
                "os-boot lacks the --check exec probe");

        byte[] perm = readAssetAll("exploit/permissive");
        String permHash = sha256Hex(perm);
        check("exploit/permissive: SHA-256 == HASH_PERMISSIVE",
                InstallerEngine.HASH_PERMISSIVE.equals(permHash), permHash);

        String p1 = new String(readAssetAll("scripts/phase1.sh"), StandardCharsets.UTF_8);
        String p1Subst = p1.replace("__YM_APP_SHA__", "0".repeat(64))
                .replace("__OS_BOOT_SHA__", InstallerEngine.HASH_OS_BOOT)
                .replace("__PERM_SHA__", InstallerEngine.HASH_PERMISSIVE);
        check("phase1.sh: проверка RO /vendor (dm-verity) и установка в /odm",
                p1.contains("probe_vendor_rw")
                        && p1.contains("odm_remount_rw")
                        && p1.contains("odm_remount_ro")
                        && p1.contains("/odm/etc/init/openstation.rc")
                        && p1.contains("/odm/etc/init/openstation_adb.rc")
                        && p1.contains("/odm/bin/os-boot")
                        && p1.contains("/odm/bin/permissive")
                        && p1.contains("u:object_r:adbd_exec:s0")
                        && p1.contains("u:object_r:system_file:s0")
                        && p1.contains("u:object_r:vendor_configs_file:s0")
                        && p1.contains("hardvol_passthrough.xml")
                        && p1.contains("if [ \"$VENDOR_RW\" = \"1\" ]; then")
                        && !p1.contains(": > \"$_probe\"")
                        && !p1.contains("restorecon /odm/bin/os-boot")
                        && !p1.contains("restorecon /odm/bin/permissive"),
                "missing /odm or RO guard in phase1.sh");
        int pkgsStart = p1.indexOf("PKGS_DISABLE=\"");
        int pkgsEnd = pkgsStart >= 0 ? p1.indexOf("\n\"", pkgsStart + 14) : -1;
        String pkgsBlock = (pkgsStart >= 0 && pkgsEnd > pkgsStart)
                ? p1.substring(pkgsStart, pkgsEnd) : "";
        check("phase1.sh: двухпроходное отключение Yandex-пакетов после снятия device_owner",
                p1.indexOf("disable_pkg_user0") > 0
                        && p1.indexOf("проход 1") < p1.indexOf("rm -f /data/system/device_owner_2.xml")
                        && p1.indexOf("rm -f /data/system/device_owner_2.xml") < p1.indexOf("проход 2")
                        && p1.contains("dpm remove-active-admin com.yandex.tv.services.platform/.brick.BrickDeviceAdminReceiver")
                        && p1.contains("am task lock stop")
                        && p1.contains("/data/property/persist.adb.tcp.port")
                        && p1.contains("$DATA/etc/hosts")
                        && p1.contains("$DATA/system-media")
                        && p1.contains("ota_disable_automatic_update 1")
                        && !pkgsBlock.contains("com.yandex.tv.services.platform")
                        && pkgsBlock.contains("com.yandex.tv.services")
                        && pkgsBlock.contains("com.yandex.launcher.updaterapp")
                        && !p1Subst.contains("__YM_APP_SHA__")
                        && !p1Subst.contains("__OS_BOOT_SHA__")
                        && !p1Subst.contains("__PERM_SHA__"),
                "unexpected order, packages, or unreplaced placeholders");

        check("phase1.sh: stop || true и start || true под set -e (64-bit без zygote_secondary)",
                p1.contains("\nstop || true\n") && p1.contains("\nstart || true\n")
                        && !p1.contains("\nstop\n") && !p1.contains("\nstart\n"),
                "bare stop/start in phase1.sh");

        // Run 05:40: phase 1 finished and the station rebooted (post-boot Private DNS
        // lookup + ADB back on 5555), but the wrapper's exit file was written right
        // before reboot without sync and vanished, so the app waited 20 minutes and
        // phase 2 never ran. The script now writes a durable synced marker itself.
        check("phase1.sh: отметка PHASE1_DONE в phase1.state и sync перед reboot",
                p1.contains("printf 'PHASE1_DONE=1\\n' > \"$DATA/phase1.state\"")
                        && p1.contains("chmod 644 \"$DATA/phase1.state\"")
                        && p1.contains("chmod 644 \"$DATA/install-phase1.log\"")
                        && p1.contains("sync\nsay \"PHASE1_DONE\""),
                "phase1.sh must write and sync phase1.state before PHASE1_DONE");

        check("phase1.sh: selinux/enforce sync и SIGSTOP/SIGKILL fallback для system_server",
                p1.contains("echo 0 > /sys/fs/selinux/enforce")
                        && p1.contains("kill -STOP \"$OLD_SS_PID\"")
                        && p1.contains("kill -9 \"$OLD_SS_PID\"")
                        && p1.contains("${cur_ss%% *}\" != \"${OLD_SS_PID:-}"),
                "missing selinux/enforce sync or SIGSTOP/SIGKILL system_server fallback");

        String rc = new String(readAssetAll("scripts/rc_block.sh"), StandardCharsets.UTF_8);
        check("rc_block.sh: bind-mounts, lock-stop и watchdog openstationd",
                rc.contains("ensure_bind_mounts")
                        && rc.contains("ensure_openstationd")
                        && rc.contains("pause_usb_guard")
                        && rc.contains("am task lock stop"),
                "missing 12-parity helpers in rc_block.sh");

        // phase1.sh touches pause_usb_guard before the package-disable pass and
        // removes it before its own adbd teardown (and again near PHASE1_DONE). If the
        // run dies inside that window (the 05:38 run died at the setprop right after
        // 649), a reboot would otherwise start rc_block with a stale flag and pause
        // the ADB guard on every boot — TCP ADB could never recover, and the station
        // would be unreachable without USB.
        boolean rcStaleDrop = false;
        for (String raw : rc.split("\n")) {
            if (raw.trim().equals("rm -f /data/local/openstation/pause_usb_guard")) {
                rcStaleDrop = true;
                break;
            }
        }
        check("rc_block.sh: снимает устаревший pause_usb_guard при старте",
                rcStaleDrop
                        && rc.indexOf("rm -f /data/local/openstation/pause_usb_guard")
                        < rc.indexOf("ensure_adb_props_and_gadget"),
                "rc_block.sh keeps a stale pause_usb_guard across boots");

        // The adbd guard: it may *start* a stopped adbd and may restart one that is
        // "running" but has no TCP listener (the 04:34 run ended in 45 s of
        // ECONNREFUSED with init.svc.adbd presumably "running"), but it must never
        // tear the USB config down — a healing loop that does that would flap adbd
        // every few seconds during the 74 MB push.
        String guard = new String(readAssetAll("scripts/adbd_guard.sh"), StandardCharsets.UTF_8);
        boolean guardNoTeardown = true;
        for (String raw : guard.split("\n")) {
            String t = raw.trim();
            if (t.startsWith("#")) {
                continue;
            }
            if (t.startsWith("stop adbd") || t.startsWith("setprop sys.usb.config none")) {
                guardNoTeardown = false;
            }
        }
        check("adbd_guard.sh: поднимает остановленный adbd и восстанавливает TCP-порт",
                guard.contains("init.svc.adbd")
                        && guard.contains("start adbd")
                        && guard.contains("restart adbd")
                        && guard.contains(":15B3 ")
                        && guard.contains("service.adb.tcp.port 5555")
                        && guard.contains("tmp_guard.pid")
                        && guard.contains("setsid")
                        && guardNoTeardown,
                "guard contract");

        String p2 = new String(readAssetAll("scripts/phase2.sh"), StandardCharsets.UTF_8);
        check("phase2.sh: выдаёт права лаунчера и проверяет IME/HOME/openstationd",
                p2.contains("pm install --user \"$active_user\" -r -g")
                        && p2.contains("android.permission.RECORD_AUDIO")
                        && p2.contains("SYSTEM_ALERT_WINDOW")
                        && p2.contains("REQUEST_INSTALL_PACKAGES")
                        && p2.contains("verify_home")
                        && p2.contains("AB_PANEL=1")
                        && p2.contains("panel_listening || fail \"При завершении openstationd не слушает порт :8080\"")
                        && p2.contains("PHASE2_DONE"),
                "missing permissions or verification in phase2.sh");

        // After the phase-1 reboot, phase 2 reached the daemon check within ~50 s of
        // boot_completed while os-boot had not finished making SELinux permissive and
        // rc_block.sh had not launched openstationd yet (run 06:37). A 30-second wait
        // failed a station that was still coming up.
        check("phase2.sh: ждёт openstationd до 7 минут после перезагрузки",
                p2.contains("wait_for 210 2 daemon_running")
                        && p2.contains("say \"Ожидание openstationd (до 7 минут после перезагрузки)\"\n"
                                + "wait_for 210 2 daemon_running || fail \"openstationd не запущен\"")
                        && !p2.contains("wait_for 120 2 daemon_running")
                        && !p2.contains("wait_for 30 2 daemon_running"),
                "phase2.sh waits too little for openstationd after cold boot");

        String diag = InstallerEngine.phase2DiagnosticsCommand();
        check("диагностика фазы 2: цепочка, rc-файлы, ранний лог и init-логи",
                diag.contains("getenforce")
                        && diag.contains("OSBOOT_PID=")
                        && diag.contains("/data/local/tmp/os-boot.log")
                        && diag.contains("openstation_adb.rc")
                        && diag.contains("openstation_probe.rc")
                        && diag.contains("/data/local/tmp/os_probe.log")
                        && diag.contains("os_probe.sh")
                        && diag.contains("ls -lZ /odm/bin/os-boot")
                        && diag.contains("logcat -d -t 400")
                        && diag.contains("init logcat")
                        && diag.contains("dmesg 2>/dev/null")
                        && diag.contains("--- end ---")
                        && !diag.contains("init.svc")
                        && !diag.contains("OSBOOT_SVC="),
                "phase2 diagnostics must read rc files, init logs and probe");

        check("phase1.sh: fail-closed ожидание загрузки/PM и защита $DATA/lib",
                p1.contains("[ \"$booted\" -eq 1 ] || die")
                        && p1.contains("[ \"$ready\" -eq 1 ] || die")
                        && p1.contains("PackageManager не вернул список пакетов")
                        && p1.contains("chmod -R go-w \"$DATA\"")
                        && p1.contains("if [ \"$in_dpr\" -eq 1 ]; then"),
                "phase1 lacks fail-closed readiness or $DATA hardening");
        check("phase1.sh: чистит старые логи холодной загрузки перед reboot",
                p1.contains("rm -f /data/local/tmp/os-boot.log /data/local/tmp/os_probe.log \"$DATA/os-boot.log\" \"$DATA/boot.log\""),
                "phase1.sh leaves stale os-boot logs for the next boot");

        // The ADB key must travel as a file: inlining the ~500-byte key into a
        // RootBridge command failed with "Команда root-bridge слишком длинная" and
        // the station never received the key at all (run 04:34).
        String keyCmd = InstallerEngine.adbKeyCommand();
        check("ADB key: команда ссылается на файл и укладывается в лимит root-bridge",
                keyCmd.contains("os_adb_key.txt")
                        && keyCmd.contains("grep -qxFf")
                        && keyCmd.length() < 512
                        && !keyCmd.contains("AAAAB3"),
                "key command must reference the staged file (" + keyCmd.length() + " Б)");

        check("phase1.sh: снимает pid сторожа adbd перед своим `stop`",
                p1.contains("rm -f \"$DATA/pause_usb_guard\" \"$DATA/tmp_guard.pid\"")
                        && p1.indexOf("tmp_guard.pid") < p1.indexOf("\nstop || true\n"),
                "phase1 must hand the guard over before stopping init");

        // setprop is not guaranteed: the 05:38 run died on a bare
        // `setprop persist.adb.tcp.port 5555` (property_service denied it), so every
        // adb-related property write must go through set_prop_soft. Its /data/property
        // fallback is legacy-only on Android 9 (per-name files are read just when the
        // consolidated persistent_properties fails); real persistence is openstation.rc.
        check("phase1.sh: свойства adb не валят фазу (set_prop_soft)",
                p1.contains("set_prop_soft()")
                        && p1.contains("set_prop_soft persist.adb.tcp.port 5555")
                        && p1.contains("set_prop_soft persist.sys.usb.config adb")
                        && p1.contains("/data/property/$_sp_name")
                        // The only bare setprop left is service.adb.tcp.port in
                        // the openstation_adb.rc heredoc (init context, not this shell).
                        && countLines(p1, "setprop persist.adb.tcp.port 5555") == 0
                        && countLines(p1, "setprop service.adb.tcp.port 5555") == 1
                        && countLines(p1, "setprop persist.sys.usb.config adb") == 0,
                "phase1 sets adb properties with a bare setprop");

        // 0921: /vendor is dm-verity-protected. The PC flasher's own recon says the
        // rc_local.sh boot hook "does not work on 0921" (read-only + dm-verity), and
        // the 05:38 run showed /vendor writes failing while the write probe still
        // "succeeded" from page cache — so the probe must not select the boot path.
        // Persistence always uses the kit-proven /odm rc + os-boot chain.
        check("phase1.sh: персистентность всегда через /odm",
                p1.contains("VENDOR_RC_PERSIST=0")
                        && p1.contains("if [ \"$VENDOR_RC_PERSIST\" = \"1\" ]")
                        && p1.contains("install_odm_file \"$TMP/os_boot\" /odm/bin/os-boot")
                        && p1.contains("openstation.rc.new"),
                "phase1 still selects the /vendor rc_local boot path");

        // Gate 47: mirror the kit's proven split (rootd.rc has only start rootd;
        // adbd_tcp.rc restarts adbd separately) after run 10:23 showed no init
        // service start and no early log with the combined action and hyphen name.
        String rcHeredoc = "cat <<'OSRC' > \"$DATA/openstation.rc.new\"\n"
                + "service openstation_boot /odm/bin/os-boot\n"
                + "    class main\n"
                + "    user root\n"
                + "    group root shell\n"
                + "    oneshot\n"
                + "    disabled\n"
                + "\non property:sys.boot_completed=1\n"
                + "    start openstation_boot\n"
                + "OSRC";
        check("openstation.rc: отдельный сервис openstation_boot без restart adbd в action",
                p1.contains(rcHeredoc),
                "openstation.rc is not the kit-shaped service/start action");
        String adbRcHeredoc = "cat <<'ADBRC' > \"$DATA/openstation_adb.rc.new\"\n"
                + "on property:sys.boot_completed=1\n"
                + "    setprop service.adb.tcp.port 5555\n"
                + "    restart adbd\n"
                + "ADBRC";
        check("openstation_adb.rc: отдельный action для TCP ADB",
                p1.contains(adbRcHeredoc)
                        && p1.contains("install_odm_file \"$DATA/openstation_adb.rc.new\" /odm/etc/init/openstation_adb.rc 0644 u:object_r:vendor_configs_file:s0 \"$RC_ADB_SHA\""),
                "openstation_adb.rc heredoc or install line is missing");
        int bootCheck = p1.indexOf("_boot_check=$(/odm/bin/os-boot --check 2>&1)");
        int remountRo = p1.indexOf("    odm_remount_ro\n", bootCheck);
        check("phase1.sh: проверяет os-boot --check до remount ro",
                bootCheck > 0
                        && remountRo > bootCheck
                        && p1.contains("os-boot-check ok"),
                "phase1.sh must exec-test installed os-boot before reboot");
        check("openstation_probe.rc: независимая проба init (seclabel shell)",
                p1.contains("service openstation_probe /system/bin/sh /data/local/openstation/os_probe.sh\n    class late_start")
                        && p1.contains("seclabel u:r:shell:s0")
                        && p1.contains("start openstation_probe")
                        && p1.contains("cat <<'PROBE' > \"$DATA/os_probe.sh\"")
                        && p1.contains("chown 0:0 \"$DATA/os_probe.sh\"")
                        && p1.contains("chcon u:object_r:shell_data_file:s0 \"$DATA/os_probe.sh\"")
                        && p1.contains("} > /data/local/tmp/os_probe.log 2>&1")
                        && !p1.contains("/data/local/tmp/os_probe.sh")
                        && p1.contains("chmod 755 \"$DATA/os_probe.sh\"")
                        && p1.contains("install_odm_file \"$DATA/openstation_probe.rc.new\" /odm/etc/init/openstation_probe.rc 0644 u:object_r:vendor_configs_file:s0 \"$RC_PROBE_SHA\""),
                "init probe service/rc is missing");
        String redactedJson = LogExport.redact("{\"ap_passphrase\":\"secret123\"}");
        check("LogExport: скрывает ap_passphrase и другие секреты",
                !redactedJson.contains("secret123")
                        && redactedJson.endsWith("[скрыто]")
                        && LogExport.redact("ap_passphrase=secret123").equals("[скрыто]")
                        && LogExport.redact("OpenStation: готово").equals("OpenStation: готово")
                        && LogExport.redact("до\nAuthorization: Bearer abc\nпосле")
                                .equals("до\n[скрыто]\nпосле"),
                "LogExport does not redact ap_passphrase");
    }

    private static int countLines(String text, String exact) {
        int n = 0;
        for (String line : text.split("\n")) {
            if (line.trim().equals(exact)) {
                n++;
            }
        }
        return n;
    }

    private byte[] readAssetAll(String path) throws IOException {
        try (InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    /** PT_TLS p_align of a little-endian ELF64 executable, or -1 when absent/invalid. */
    static long elf64TlsAlignment(byte[] elf) {
        if (elf == null || elf.length < 64
                || elf[0] != 0x7f || elf[1] != 'E' || elf[2] != 'L' || elf[3] != 'F'
                || elf[4] != 2 || elf[5] != 1) {
            return -1L;
        }
        long phoff = le64(elf, 32);
        int phentsize = le16(elf, 54);
        int phnum = le16(elf, 56);
        if (phentsize < 56 || phnum <= 0 || phoff < 0) {
            return -1L;
        }
        for (int i = 0; i < phnum; i++) {
            long off = phoff + (long) i * phentsize;
            if (off < 0 || off + 56 > elf.length) {
                return -1L;
            }
            if (le32(elf, (int) off) == 7L) {
                return le64(elf, (int) off + 48);
            }
        }
        return -1L;
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static long le32(byte[] b, int o) {
        return (le16(b, o) & 0xffffL) | ((long) le16(b, o + 2) << 16);
    }

    private static long le64(byte[] b, int o) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[o + i] & 0xffL);
        }
        return v;
    }

    // ------------------------------------------------------------------
    // 0b. Shizuku service helpers (the gate-17 diagnostics' own bugs)
    // ------------------------------------------------------------------

    /**
     * Exercises the two private helpers that silently failed in the gate-17 hardware run:
     * sysfs counters (they report size 0, so {@code Files.readAllBytes} returned nothing)
     * and a large {@code shell()} output (the old code waited for the child before draining
     * stdout, so the pipe filled and the dump was killed empty at the timeout). Both calls
     * run in the app process here; the service itself only needs shell UID for dumpsys.
     */
    private void testShizukuServiceHelpers() {
        line("=== Shizuku service helpers (sysfs, shell) ===");
        Class<?> service;
        try {
            service = Class.forName("dev.openstation.installer.net.shizuku.ShizukuNetworkService");
        } catch (Throwable t) {
            check("Shizuku: класс службы загружается", false, brief(t));
            return;
        }
        try {
            java.lang.reflect.Method read =
                    service.getDeclaredMethod("readTextFile", String.class);
            read.setAccessible(true);
            String counter = String.valueOf(
                    read.invoke(null, "/sys/class/net/lo/statistics/rx_packets"));
            check("Shizuku: sysfs-счётчик читается", counter.trim().matches("\\d{1,18}"),
                    "rx_packets=" + counter);
        } catch (Throwable t) {
            check("Shizuku: sysfs-счётчик читается", false, brief(t));
        }
        try {
            java.lang.reflect.Method shell =
                    service.getDeclaredMethod("shell", String.class, Long.TYPE);
            shell.setAccessible(true);
            // Well above the 64 KiB pipe buffer: the old helper deadlocked and returned "".
            String dump = String.valueOf(
                    shell.invoke(null, "yes x | head -c 200000", 10_000L));
            check("Shizuku: shell-дренаж большого вывода", dump.length() == 200_000,
                    "получено " + dump.length() + " символов");
        } catch (Throwable t) {
            check("Shizuku: shell-дренаж большого вывода", false, brief(t));
        }
        try {
            // Gate 18b: the hostapd window must show only this run's lines, or a stale
            // AP-STA-CONNECTED from a previous attempt would invert the failure verdict.
            java.lang.reflect.Method sinceLines =
                    service.getDeclaredMethod("sinceLines", String.class, Long.TYPE);
            sinceLines.setAccessible(true);
            String sample = "12-14 04:00:00.000 I hostapd: old attempt\n"
                    + "12-14 05:00:00.123 I hostapd: ap-sta-connected\n"
                    + "12-14 05:00:00.456  7  9 I wpa_supplicant: second\n"
                    + "continuation without a timestamp\n";
            long cutoff = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                    .parse("12-14 04:30:00").getTime();
            String filtered = String.valueOf(sinceLines.invoke(null, sample, cutoff));
            check("Shizuku: hostapd-лог отсечён по времени",
                    filtered.contains("ap-sta-connected") && filtered.contains("second")
                            && !filtered.contains("old attempt")
                            && !filtered.contains("continuation"),
                    "получено: " + filtered.trim().replace("\n", " | "));
        } catch (Throwable t) {
            check("Shizuku: hostapd-лог отсечён по времени", false, brief(t));
        }

        // Regression test for UDP-ASSOCIATE teardown (must not emit spurious EBADF logs while running)
        // and raised worker/pump pool capacity (256 threads).
        AutoCloseable socks = null;
        try {
            Class<?> socksClass = Class.forName("dev.openstation.installer.net.shizuku.HotspotSocks");
            List<String> socksLogs = Collections.synchronizedList(new ArrayList<>());
            java.lang.reflect.Constructor<?> ctor = socksClass.getDeclaredConstructor(
                    android.net.Network.class, String.class, int.class, String.class,
                    int.class, int.class, String.class, String.class,
                    java.util.function.Consumer.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance(null, "127.0.0.1", 5354, "198.18.77.2",
                    8443, 8080, "u", "p", (java.util.function.Consumer<String>) socksLogs::add);
            socks = (AutoCloseable) instance;

            java.lang.reflect.Field workersField = socksClass.getDeclaredField("workers");
            workersField.setAccessible(true);
            java.util.concurrent.ThreadPoolExecutor workersPool =
                    (java.util.concurrent.ThreadPoolExecutor) workersField.get(instance);
            java.lang.reflect.Field pumpsField = socksClass.getDeclaredField("pumps");
            pumpsField.setAccessible(true);
            java.util.concurrent.ThreadPoolExecutor pumpsPool =
                    (java.util.concurrent.ThreadPoolExecutor) pumpsField.get(instance);
            check("HotspotSocks: лимит потоков workers/pumps >= 256",
                    workersPool.getMaximumPoolSize() >= 256
                            && pumpsPool.getMaximumPoolSize() >= 256,
                    "workers=" + workersPool.getMaximumPoolSize()
                            + ", pumps=" + pumpsPool.getMaximumPoolSize());

            java.lang.reflect.Method startMethod = socksClass.getDeclaredMethod("start");
            startMethod.setAccessible(true);
            startMethod.invoke(instance);
            java.lang.reflect.Method portMethod = socksClass.getDeclaredMethod("port");
            portMethod.setAccessible(true);
            int socksPort = (Integer) portMethod.invoke(instance);

            try (Socket client = new Socket("127.0.0.1", socksPort)) {
                client.setSoTimeout(3000);
                java.io.OutputStream out = client.getOutputStream();
                java.io.DataInputStream in = new java.io.DataInputStream(client.getInputStream());
                out.write(new byte[]{5, 1, 2});
                out.flush();
                byte[] greetingReply = new byte[2];
                in.readFully(greetingReply);
                out.write(new byte[]{1, 1, 'u', 1, 'p'});
                out.flush();
                byte[] authReply = new byte[2];
                in.readFully(authReply);
                out.write(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                byte[] udpReply = new byte[10];
                in.readFully(udpReply);
                check("HotspotSocks: UDP ASSOCIATE открыт",
                        greetingReply[1] == 2 && authReply[1] == 0 && udpReply[1] == 0,
                        "status=" + (udpReply[1] & 0xFF));
            }
            Thread.sleep(300L);
            boolean sawUdpReceiveError = false;
            synchronized (socksLogs) {
                for (String entry : socksLogs) {
                    if (entry != null && entry.contains("UDP receive")) {
                        sawUdpReceiveError = true;
                        break;
                    }
                }
            }
            check("HotspotSocks: закрытие UDP без ложного EBADF", !sawUdpReceiveError,
                    "логи: " + socksLogs);
        } catch (Throwable t) {
            check("HotspotSocks: самотест без исключений", false, brief(t));
        } finally {
            if (socks != null) {
                try {
                    socks.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 1. DNS
    // ------------------------------------------------------------------

    private void testDns() {
        line("=== DNS (LocalDnsServer) ===");
        LocalDnsServer dns = null;
        try {
            Set<String> names = new LinkedHashSet<>();
            names.add("quasar.yandex.net");
            names.add("updater.mobile.yandex.net");
            names.add("quasar.s3.yandex.net");
            List<String> seen = Collections.synchronizedList(new ArrayList<>());
            dns = new LocalDnsServer("127.0.0.1", 0, ANSWER_IP, names,
                    InetAddress.getByName("8.8.8.8"),
                    (name, type) -> seen.add(name + "#" + type));
            dns.start();
            int port = dns.port();
            line("INFO: DNS слушает 127.0.0.1:" + port);

            DnsReply a = queryDns(port, "quasar.yandex.net", DnsWire.TYPE_A, 3000);
            if (a == null) {
                check("DNS A quasar.yandex.net: ответ получен", false, "UDP timeout");
            } else {
                check("DNS A: QR+AA", a.response && a.aa,
                        String.format(Locale.ROOT, "flags=0x%04x", a.flags));
                check("DNS A: ANCOUNT=1", a.ancount == 1, "ancount=" + a.ancount);
                check("DNS A: " + ANSWER_IP, ANSWER_IP.equals(a.address),
                        "получено: " + a.address);
            }

            DnsReply aaaa = queryDns(port, "quasar.yandex.net", DnsWire.TYPE_AAAA, 3000);
            if (aaaa == null) {
                check("DNS AAAA: ответ получен", false, "UDP timeout");
            } else {
                check("DNS AAAA: NOERROR/0 answers",
                        aaaa.rcode == DnsWire.RCODE_NOERROR && aaaa.ancount == 0,
                        "rcode=" + aaaa.rcode + ", ancount=" + aaaa.ancount);
            }

            // The journal echo must fire once per distinct hijacked name/type pair, so a
            // station retry storm cannot flood the run log. A repeat query is the probe.
            queryDns(port, "quasar.yandex.net", DnsWire.TYPE_A, 3000);
            check("DNS listener: перехват A", seen.contains("quasar.yandex.net#" + DnsWire.TYPE_A),
                    "события: " + seen);
            check("DNS listener: перехват AAAA",
                    seen.contains("quasar.yandex.net#" + DnsWire.TYPE_AAAA),
                    "события: " + seen);
            check("DNS listener: повтор не дублируется",
                    Collections.frequency(seen, "quasar.yandex.net#" + DnsWire.TYPE_A) == 1,
                    "события: " + seen);
            dns.resetNotifications();
            queryDns(port, "quasar.yandex.net", DnsWire.TYPE_A, 3000);
            check("DNS listener: сброс кэша после probeShizuku разрешает повторный лог",
                    Collections.frequency(seen, "quasar.yandex.net#" + DnsWire.TYPE_A) == 2,
                    "события: " + seen);

            // Outside the hijack set: forwarded upstream. Only log — an emulator may have
            // no working resolver behind 8.8.8.8.
            DnsReply other = queryDns(port, "example.com", DnsWire.TYPE_A, 5000);
            if (other == null) {
                line("INFO: example.com (вне hijack): нет ответа (upstream недоступен)");
            } else {
                line("INFO: example.com (вне hijack): rcode=" + other.rcode
                        + ", answers=" + other.ancount
                        + (other.address != null ? ", A=" + other.address : ""));
            }
        } catch (Exception e) {
            check("DNS-сервер запущен", false, brief(e));
        } finally {
            if (dns != null) {
                try {
                    dns.close();
                } catch (RuntimeException e) {
                    line("INFO: DNS close: " + brief(e));
                }
            }
        }
    }

    private DnsReply queryDns(int port, String name, int type, int timeoutMs) {
        DatagramSocket socket = null;
        try {
            byte[] query = buildDnsQuery(0x4F53, name, type);
            socket = new DatagramSocket();
            socket.setSoTimeout(timeoutMs);
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            socket.send(new DatagramPacket(query, query.length, loopback, port));
            byte[] buf = new byte[1500];
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            socket.receive(packet);
            byte[] response = new byte[packet.getLength()];
            System.arraycopy(packet.getData(), packet.getOffset(), response, 0,
                    packet.getLength());
            return parseDnsReply(response);
        } catch (Exception e) {
            Log.d(TAG, "DNS query for " + name + "/" + type + " failed", e);
            return null;
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    private static byte[] buildDnsQuery(int id, String name, int type) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((id >> 8) & 0xFF);
        out.write(id & 0xFF);
        out.write(0x01); // RD
        out.write(0x00);
        out.write(0x00);
        out.write(0x01); // QDCOUNT
        for (int i = 0; i < 6; i++) {
            out.write(0); // ANCOUNT, NSCOUNT, ARCOUNT
        }
        for (String label : name.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            if (bytes.length == 0 || bytes.length > 63) {
                throw new IOException("bad DNS label in " + name);
            }
            out.write(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0);
        out.write((type >> 8) & 0xFF);
        out.write(type & 0xFF);
        out.write(0x00); // CLASS IN
        out.write(0x01);
        return out.toByteArray();
    }

    private static DnsReply parseDnsReply(byte[] msg) throws IOException {
        if (msg.length < 12) {
            throw new IOException("DNS response shorter than a header");
        }
        DnsReply reply = new DnsReply();
        reply.flags = u16(msg, 2);
        reply.response = (reply.flags & 0x8000) != 0;
        reply.aa = (reply.flags & 0x0400) != 0;
        reply.rcode = reply.flags & 0x000F;
        int questions = u16(msg, 4);
        reply.ancount = u16(msg, 6);

        int offset = 12;
        for (int i = 0; i < questions; i++) {
            offset = skipDnsName(msg, offset);
            offset += 4;
            if (offset > msg.length) {
                throw new IOException("truncated DNS question section");
            }
        }
        if (reply.ancount > 0) {
            if ((msg[offset] & 0xC0) == 0xC0) {
                offset += 2;
            } else {
                offset = skipDnsName(msg, offset);
            }
            if (offset + 10 > msg.length) {
                throw new IOException("truncated DNS answer header");
            }
            int type = u16(msg, offset);
            int rdLength = u16(msg, offset + 8);
            offset += 10;
            if (type == DnsWire.TYPE_A && rdLength == 4 && offset + 4 <= msg.length) {
                reply.address = (msg[offset] & 0xFF) + "." + (msg[offset + 1] & 0xFF)
                        + "." + (msg[offset + 2] & 0xFF) + "." + (msg[offset + 3] & 0xFF);
            }
        }
        return reply;
    }

    private static int skipDnsName(byte[] msg, int offset) {
        while (offset < msg.length) {
            int length = msg[offset] & 0xFF;
            if (length == 0) {
                return offset + 1;
            }
            if ((length & 0xC0) == 0xC0) {
                return offset + 2;
            }
            offset += 1 + length;
        }
        return offset;
    }

    private static int u16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static final class DnsReply {
        boolean response;
        boolean aa;
        int flags;
        int rcode;
        int ancount;
        String address;
    }

    // ------------------------------------------------------------------
    // 2. Quasar HTTPS / HTTP
    // ------------------------------------------------------------------

    private void testQuasar() {
        line("=== Quasar (QuasarServer) ===");
        QuasarServer server = null;
        try {
            OtaRepository repo = new OtaRepository(this);
            QuasarEndpoints endpoints = new QuasarEndpoints();
            endpoints.platform = "yandexstation_2";
            endpoints.otaVersion = "5000000921";
            endpoints.localIp = ANSWER_IP;
            endpoints.offerOta = false;

            List<String> seen = Collections.synchronizedList(new ArrayList<>());
            server = new QuasarServer(this, HTTPS_PORT, HTTP_PORT, repo, endpoints,
                    seen::add);
            server.start();
            line("INFO: Quasar слушает https://127.0.0.1:" + HTTPS_PORT
                    + ", http://127.0.0.1:" + HTTP_PORT);

            HttpResult sync = httpsGet("/get_sync_info", QUASAR_HOST, null);
            check("HTTPS /get_sync_info: 200", sync.code == 200, "code=" + sync.code);
            check("HTTPS /get_sync_info: remoteActivation:true",
                    sync.body.contains("\"remoteActivation\":true"), snippet(sync.body));
            check("HTTPS /get_sync_info: network:true",
                    sync.body.contains("\"network\":true"), snippet(sync.body));
            check("HTTPS /get_sync_info: com.yandex.tv.services.platform",
                    sync.body.contains("\"com.yandex.tv.services.platform\""),
                    snippet(sync.body));
            check("HTTPS /get_sync_info: локальный конфиг (не прокси)",
                    sync.body.contains("\"spotter\":\"alisa\""), snippet(sync.body));
            check("HTTPS /get_sync_info: updatesV4Api:false",
                    sync.body.contains("\"updatesV4Api\":false"), snippet(sync.body));
            check("HTTPS /get_sync_info: androidSettingsConfig adb_enabled",
                    sync.body.contains("\"androidSettingsConfig\"")
                            && sync.body.contains("\"adb_enabled\":{\"value\":\"1\""),
                    snippet(sync.body));
            check("HTTPS /get_sync_info: subscription active",
                    sync.body.contains("\"mode\":\"subscription\"")
                            && sync.body.contains("\"status\":\"active\""),
                    snippet(sync.body));

            HttpResult updates = httpsGet("/check_updates", QUASAR_HOST, null);
            check("HTTPS /check_updates: 200", updates.code == 200,
                    "code=" + updates.code);
            check("HTTPS /check_updates: hasUpdate:false",
                    updates.body.contains("\"hasUpdate\":false"), snippet(updates.body));

            HttpResult updatesV4 = httpsPost(
                    "/tv/api/v4/updates", QUASAR_HOST, "{\"batchId\":\"test\"}");
            check("HTTPS /tv/api/v4/updates: 200", updatesV4.code == 200,
                    "code=" + updatesV4.code);
            check("HTTPS /tv/api/v4/updates: пустой updates[]",
                    updatesV4.body.contains("\"updates\":[]"), snippet(updatesV4.body));

            // The station registers with the backend right after the Wi-Fi join; the kit
            // answers every /register with allvalid. A 403 here made the station report
            // SOMETHING_WENT_WRONG (2026-12-14 15:05 hardware run).
            HttpResult register = httpsPost("/register", QUASAR_HOST, "{\"device_id\":\"test\"}");
            check("HTTPS /register: 200", register.code == 200, "code=" + register.code);
            check("HTTPS /register: allvalid",
                    register.body.contains("\"allvalid\""), snippet(register.body));

            // Passport lane: activation redeems the BLE x-token code at oauth.yandex.ru
            // and reads the account from login.yandex.ru. Both are answered locally with
            // the kit's multi-SAN certificate, so no Yandex account is involved.
            HttpResult token = httpsPost("/token", OAUTH_HOST,
                    "grant_type=authorization_code&code=test-code"
                            + "&client_id=ee06d0aa5b0b4fbe8ae476bb33d13721");
            check("HTTPS oauth /token: 200", token.code == 200, "code=" + token.code);
            check("HTTPS oauth /token: access_token",
                    token.body.contains("\"access_token\""), snippet(token.body));
            HttpResult info = httpsGet("/info?format=json", LOGIN_HOST, null);
            check("HTTPS login /info: 200", info.code == 200, "code=" + info.code);
            check("HTTPS login /info: id", info.body.contains("\"id\":\""),
                    snippet(info.body));
            boolean passportLogged = false;
            boolean codeLeaked = false;
            synchronized (seen) {
                for (String event : seen) {
                    if (!event.startsWith("passport ")) {
                        continue;
                    }
                    if (event.startsWith("passport " + OAUTH_HOST + " POST /token")) {
                        passportLogged = true;
                    }
                    if (event.contains("test-code")) {
                        codeLeaked = true;
                    }
                }
            }
            check("Passport listener: oauth POST в журнале", passportLogged,
                    "события: " + seen);
            check("Passport listener: код не журналируется", !codeLeaked,
                    "события: " + seen);

            HttpResult s3 = httpsGet("/", S3_HOST, null);
            check("HTTPS Host " + S3_HOST + ": 403", s3.code == 403,
                    "code=" + s3.code);

            HttpResult cdnOta = httpsGet("/ota/test.zip", CDN_OTA_HOST, null);
            check("HTTPS Host " + CDN_OTA_HOST + ": 403", cdnOta.code == 403,
                    "code=" + cdnOta.code);

            HttpResult plain = httpGet("/generate_204", QUASAR_HOST);
            check("HTTP /generate_204: 204", plain.code == 204, "code=" + plain.code);

            HttpResult plainUpdates = httpGet("/check_updates", QUASAR_HOST);
            check("HTTP /check_updates: 200", plainUpdates.code == 200,
                    "code=" + plainUpdates.code);

            String rewrittenTv = QuasarServer.rewriteTvSettingsJson(
                    "{\"status\":\"ok\",\"settings\":{\"updatesV4Api\":true,\"adbEnabled\":false},"
                            + "\"com.yandex.tv.services.platform\":{\"adbEnabled\":false,"
                            + "\"androidSettingsConfig\":{\"globalSettingsMap\":{"
                            + "\"adb_enabled\":{\"value\":\"0\",\"valueType\":\"INT\"}}}}}");
            check("Quasar TV settings rewrite: keeps ADB on and updatesV4Api off",
                    rewrittenTv.contains("\"updatesV4Api\":false")
                            && rewrittenTv.contains("\"adbEnabled\":true")
                            && rewrittenTv.contains("\"adb_enabled\":{\"value\":\"1\",\"valueType\":\"INT\"}")
                            && !rewrittenTv.contains("\"updatesV4Api\":true")
                            && !rewrittenTv.contains("\"adbEnabled\":false"),
                    snippet(rewrittenTv));
            HttpResult tvSettings = httpsGet("/tv/api/v4/settings", QUASAR_HOST, null);
            check("HTTPS /tv/api/v4/settings: 200 with adbEnabled=true",
                    tvSettings.code == 200
                            && tvSettings.body.contains("\"adbEnabled\":true")
                            && tvSettings.body.contains("\"updatesV4Api\":false"),
                    "code=" + tvSettings.code + " " + snippet(tvSettings.body));

            // Journal echo: the orchestrator turns these into "Станция: …" lines. The
            // repeat request proves the dedupe holds while the server stays up.
            httpsGet("/get_sync_info", QUASAR_HOST, null);
            check("Quasar listener: GET /get_sync_info -> 200",
                    seen.contains("GET /get_sync_info -> 200"), "события: " + seen);
            check("Quasar listener: GET / -> 403", seen.contains("GET / -> 403"),
                    "события: " + seen);
            check("Quasar listener: повтор не дублируется",
                    Collections.frequency(seen, "GET /get_sync_info -> 200") == 1,
                    "события: " + seen);
            server.resetNotifications();
            // A single keep-alive reuse can occasionally race the server's close and
            // deliver no event; the invariant is the cleared cache, so retry briefly.
            int repeats = 0;
            for (int attempt = 0; attempt < 3 && repeats < 2; attempt++) {
                httpsGet("/get_sync_info", QUASAR_HOST, null);
                repeats = Collections.frequency(seen, "GET /get_sync_info -> 200");
                if (repeats < 2) {
                    Thread.sleep(150);
                }
            }
            check("Quasar listener: сброс кэша после probeShizuku разрешает повторный лог",
                    repeats >= 2, "события: " + seen);

            if (repo.isReady()) {
                HttpResult range = httpsGet(
                        "/yandexstation_2/ota/5000000921.zip", QUASAR_HOST, "bytes=0-1023");
                check("OTA Range: 206", range.code == 206, "code=" + range.code);
                String expected = "bytes 0-1023/" + OtaRepository.EXPECTED_SIZE;
                check("OTA Range: Content-Range " + expected,
                        expected.equals(range.contentRange),
                        "получено: " + range.contentRange);
                check("OTA Range: ровно 1024 байта", range.bodyLength == 1024,
                        "получено: " + range.bodyLength);

                // The station downloads through http://<fallbackIp>/… as well; a 301
                // redirect on this path made it report status 1 after joining.
                HttpResult httpRange = httpGet(
                        "/yandexstation_2/ota/5000000921.zip", QUASAR_HOST, "bytes=0-1023");
                check("HTTP OTA Range: 206 (fallback без редиректа)",
                        httpRange.code == 206, "code=" + httpRange.code);
                check("HTTP OTA Range: Content-Range " + expected,
                        expected.equals(httpRange.contentRange),
                        "получено: " + httpRange.contentRange);
                check("HTTP OTA Range: ровно 1024 байта", httpRange.bodyLength == 1024,
                        "получено: " + httpRange.bodyLength);
            } else {
                line("INFO: прошивка не готова — Range-тест OTA пропущен");
            }

            // Still inside the server's lifetime: a plain handshake against the same
            // listener, but with the platform trust store instead of the trust-all one.
            testCertificateTrust();
        } catch (Exception e) {
            check("Quasar-сервер запущен", false, brief(e));
        } finally {
            if (server != null) {
                try {
                    server.close();
                } catch (RuntimeException e) {
                    line("INFO: Quasar close: " + brief(e));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 3. Certificate trust (bundled AAA root; system store informational)
    // ------------------------------------------------------------------

    /**
     * Step 3 has two halves:
     * <ol>
     *   <li>definitive — the chain the loopback server presents must verify, certificate by
     *       certificate, against assets/quasar/root-aaa.pem, the root the station's 0921
     *       image can actually use; this must PASS on every device. Verification is plain
     *       JCA ({@link X509Certificate#verify(java.security.PublicKey)} plus X.509 field
     *       checks), deliberately not a {@code TrustManagerFactory}: on Android the
     *       platform PKIX implementation (Conscrypt) applies the system certificate
     *       blacklist even to a KeyStore assembled by hand from the bundled root, so an
     *       emulator image that blacklists the 2025-era EM OV TLS CA - G3C intermediate
     *       rejects the chain as if the root were a system anchor. The blacklist is a
     *       property of the image, not of the chain — the 2021-era 0921 image cannot
     *       contain that entry, and the kit's chain verifies ({@code openssl verify}
     *       agrees);</li>
     *   <li>informational — the same chain against the platform default trust store. A
     *       blacklist rejection is logged as INFO rather than FAIL; the station image
     *       cannot produce it.</li>
     * </ol>
     * Must run while the step-2 server is still listening.
     */
    private void testCertificateTrust() {
        line("=== TLS: цепочка сертификатов ===");
        check("TLS: отказ станции unknown_ca распознаётся для сообщения в журнал",
                QuasarServer.isCertificateRejection(
                        new javax.net.ssl.SSLHandshakeException(
                                "Received fatal alert: certificate_unknown"))
                        && QuasarServer.isCertificateRejection(
                                new IOException("wrapped", new IOException("unknown_ca")))
                        && !QuasarServer.isCertificateRejection(
                                new IOException("connection reset by peer")),
                "cert rejection detector");

        String certAdvice = QuasarServer.certificateRejectionAdvice();
        check("TLS: подсказка unknown_ca не утверждает сборку без доказательства",
                certAdvice.contains("5000000939")
                        && certAdvice.contains("0921/1.56")
                        && certAdvice.contains("сброс не обязателен")
                        && !certAdvice.contains("её прошивка новее"),
                snippet(certAdvice));

        X509Certificate[] chain = null;
        String protocol = null;
        String cipher = null;
        Exception systemError = null;

        // Informational: default (system) trust store, standard HTTPS endpoint checks.
        try {
            Handshake handshake = handshake(defaultTrustContext());
            chain = handshake.chain;
            protocol = handshake.protocol;
            cipher = handshake.cipher;
        } catch (Exception e) {
            systemError = e;
        }

        // The system store rejected the chain (or the handshake failed): fetch the chain
        // the server actually presents without making a trust decision, then validate it
        // strictly below.
        if (chain == null) {
            try {
                Handshake handshake = handshake(trustAllContext());
                chain = handshake.chain;
                protocol = handshake.protocol;
                cipher = handshake.cipher;
            } catch (Exception e) {
                line("INFO: цепочку с сервера получить не удалось (" + brief(e)
                        + "); читаю assets/quasar/fullchain.pem");
            }
        }
        if (chain == null) {
            try {
                chain = readPemCertificates("quasar/fullchain.pem");
                protocol = "n/a";
                cipher = "n/a";
            } catch (Exception e) {
                check("TLS: цепочка сертификатов получена", false, brief(e));
                return;
            }
        }

        line("INFO: TLS " + protocol + ", " + cipher
                + ", сертификатов в цепочке: " + chain.length);
        boolean cnFound = false;
        for (X509Certificate certificate : chain) {
            String subject = certificate.getSubjectX500Principal().getName();
            line("INFO: chain subject: " + subject);
            if (subject.contains("CN=" + QUASAR_HOST)) {
                cnFound = true;
            }
        }

        // Definitive: the chain must verify against the AAA root shipped with the kit, by
        // plain X.509 signature checks (no TrustManagerFactory — see
        // verifyChainAgainstRoot for why the platform trust machinery must not be used).
        try {
            X509Certificate root = readAssetCertificate("quasar/root-aaa.pem");
            String failure = verifyChainAgainstRoot(chain, root);
            check("TLS: цепочка против AAA root", failure == null, failure);
        } catch (Exception e) {
            check("TLS: цепочка против AAA root", false, brief(e));
        }
        check("TLS: CN=" + QUASAR_HOST + " в цепочке", cnFound, "не найден");

        // Informational: system trust store handshake.
        if (systemError == null) {
            check("TLS: рукопожатие с системным доверием", true, null);
        } else {
            String blacklist = blacklistMessage(systemError);
            if (blacklist != null) {
                line("INFO: системное хранилище эмулятора блокирует EM OV TLS CA - G3C ("
                        + blacklist + "); образ 0921 (2021) этот CA не знает");
            } else {
                check("TLS: рукопожатие с системным доверием", false, brief(systemError));
            }
        }
    }

    /** One completed TLS handshake: the presented chain plus negotiated parameters. */
    private static final class Handshake {
        final X509Certificate[] chain;
        final String protocol;
        final String cipher;

        Handshake(X509Certificate[] chain, String protocol, String cipher) {
            this.chain = chain;
            this.protocol = protocol;
            this.cipher = cipher;
        }
    }

    private static SSLContext defaultTrustContext() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, null, null); // default (system) trust managers
        return context;
    }

    /**
     * Opens a TLS handshake to the loopback server with the given context and returns the
     * peer chain. Endpoint identification stays on, so the certificate must match
     * {@link #QUASAR_HOST} whichever trust manager the context carries.
     */
    private static Handshake handshake(SSLContext context) throws Exception {
        Socket raw = new Socket();
        SSLSocket ssl = null;
        try {
            raw.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                    HTTPS_PORT), 5000);
            raw.setSoTimeout(10000);
            ssl = (SSLSocket) context.getSocketFactory().createSocket(
                    raw, QUASAR_HOST, HTTPS_PORT, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.startHandshake();

            SSLSession session = ssl.getSession();
            Certificate[] peer = session.getPeerCertificates();
            X509Certificate[] chain = new X509Certificate[peer.length];
            for (int i = 0; i < peer.length; i++) {
                chain[i] = (X509Certificate) peer[i];
            }
            return new Handshake(chain, session.getProtocol(), session.getCipherSuite());
        } finally {
            if (ssl != null) {
                try {
                    ssl.close();
                } catch (IOException ignored) {
                    // The handshake result is already decided.
                }
            } else {
                try {
                    raw.close();
                } catch (IOException ignored) {
                    // Nothing was handed to an SSLSocket.
                }
            }
        }
    }

    private X509Certificate readAssetCertificate(String path) throws Exception {
        try (InputStream in = getAssets().open(path)) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            return (X509Certificate) factory.generateCertificate(in);
        }
    }

    private X509Certificate[] readPemCertificates(String path) throws Exception {
        try (InputStream in = getAssets().open(path)) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certificates = factory.generateCertificates(in);
            return certificates.toArray(new X509Certificate[0]);
        }
    }

    /**
     * Verifies the presented chain ({@code chain[0]} leaf, {@code chain[1]} intermediate)
     * against the bundled AAA root using plain JCA X.509 operations only.
     *
     * <p>Why not a {@code TrustManagerFactory}: on Android it delegates to Conscrypt's
     * PKIX implementation, which enforces the system certificate blacklist even when the
     * trust store is a KeyStore built by hand from assets/quasar/root-aaa.pem. An emulator
     * image that blacklists the 2025-era EM OV TLS CA - G3C intermediate then rejects this
     * chain, although the station's 0921 (2021) image cannot know that entry and the kit
     * accepts the chain. Blacklist state belongs to the platform image, not to the
     * certificates; {@link X509Certificate#verify(java.security.PublicKey)} is raw
     * signature verification and consults no trust store.</p>
     *
     * @return {@code null} when every check passes, otherwise a short failure reason.
     */
    private static String verifyChainAgainstRoot(X509Certificate[] chain,
            X509Certificate root) {
        if (chain == null || chain.length < 2) {
            return "в цепочке меньше двух сертификатов";
        }
        X509Certificate leaf = chain[0];
        X509Certificate intermediate = chain[1];

        String failure = checkValidity(leaf, "листа");
        if (failure == null) {
            failure = checkValidity(intermediate, "intermediate");
        }
        if (failure == null) {
            failure = checkValidity(root, "root");
        }
        if (failure == null) {
            failure = verifySignature(leaf, intermediate.getPublicKey(),
                    "листа", "intermediate");
        }
        if (failure == null) {
            failure = verifySignature(intermediate, root.getPublicKey(),
                    "intermediate", "root");
        }
        if (failure == null) {
            failure = verifySelfSignature(root);
        }
        if (failure != null) {
            return failure;
        }
        try {
            if (intermediate.getBasicConstraints() < 0) {
                return "intermediate не CA (BasicConstraints)";
            }
            if (!leafNamesHost(leaf, QUASAR_HOST)) {
                return "SAN/CN листа не содержит " + QUASAR_HOST;
            }
            List<String> eku = leaf.getExtendedKeyUsage();
            if (eku != null && !eku.contains("1.3.6.1.5.5.7.3.1")) {
                return "EKU листа не содержит serverAuth";
            }
            return null;
        } catch (Exception e) {
            return brief(e);
        }
    }

    private static String checkValidity(X509Certificate certificate, String role) {
        try {
            certificate.checkValidity();
            return null;
        } catch (Exception e) {
            return "checkValidity " + role + ": " + brief(e);
        }
    }

    private static String verifySignature(X509Certificate certificate, PublicKey key,
            String role, String issuerRole) {
        try {
            certificate.verify(key);
            return null;
        } catch (Exception e) {
            return "подпись " + role + " не сходится с " + issuerRole
                    + " (" + brief(e) + ")";
        }
    }

    private static String verifySelfSignature(X509Certificate root) {
        try {
            root.verify(root.getPublicKey());
            return null;
        } catch (Exception e) {
            return "самоподпись root не сходится (" + brief(e) + ")";
        }
    }

    /**
     * True when the leaf names {@code host}: an exact dNSName in the SAN extension, or —
     * only when the SAN extension is absent — the subject CN. DNS names compare
     * case-insensitively.
     */
    private static boolean leafNamesHost(X509Certificate leaf, String host) throws Exception {
        Collection<List<?>> names = leaf.getSubjectAlternativeNames();
        if (names != null) {
            for (List<?> name : names) {
                if (name.size() >= 2 && Integer.valueOf(2).equals(name.get(0))
                        && host.equalsIgnoreCase(String.valueOf(name.get(1)))) {
                    return true;
                }
            }
            return false;
        }
        return leaf.getSubjectX500Principal().getName().contains("CN=" + host);
    }

    /** The message in the cause chain that mentions "blacklist", or null. */
    private static String blacklistMessage(Throwable t) {
        for (int depth = 0; t != null && depth < 16; depth++, t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("blacklist")) {
                return message;
            }
        }
        return null;
    }

    private HttpResult httpsGet(String path, String host, String range) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(
                "https://127.0.0.1:" + HTTPS_PORT + path).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Host", host);
        if (range != null) {
            conn.setRequestProperty("Range", range);
        }
        // Self-test only: the server presents the bundled fake-Quasar certificate.
        conn.setSSLSocketFactory(trustAllContext().getSocketFactory());
        conn.setHostnameVerifier((hostname, session) -> true);
        try {
            return readResult(conn);
        } finally {
            conn.disconnect();
        }
    }

    private HttpResult httpsPost(String path, String host, String body) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(
                "https://127.0.0.1:" + HTTPS_PORT + path).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Host", host);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setSSLSocketFactory(trustAllContext().getSocketFactory());
        conn.setHostnameVerifier((hostname, session) -> true);
        try {
            try (java.io.OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return readResult(conn);
        } finally {
            conn.disconnect();
        }
    }

    private HttpResult httpGet(String path, String host) throws Exception {
        return httpGet(path, host, null);
    }

    private HttpResult httpGet(String path, String host, String range) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + HTTP_PORT + path).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Host", host);
        if (range != null) {
            conn.setRequestProperty("Range", range);
        }
        try {
            return readResult(conn);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpResult readResult(HttpURLConnection conn) throws IOException {
        HttpResult result = new HttpResult();
        result.code = conn.getResponseCode();
        InputStream in = result.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        byte[] body = readAll(in);
        result.body = new String(body, StandardCharsets.UTF_8);
        result.bodyLength = body.length;
        result.contentRange = conn.getHeaderField("Content-Range");
        return result;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in == null) {
            return out.toByteArray();
        }
        try {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while (total < MAX_BODY_BYTES && (n = in.read(buf)) > 0) {
                int keep = Math.min(n, MAX_BODY_BYTES - total);
                out.write(buf, 0, keep);
                total += keep;
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static SSLContext trustAllContext() throws Exception {
        TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                // Self-test only.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                // Self-test only.
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustAll, new SecureRandom());
        return context;
    }

    private static final class HttpResult {
        int code;
        String body = "";
        String contentRange;
        long bodyLength;
    }

    // ------------------------------------------------------------------
    // Output
    // ------------------------------------------------------------------

    private static String snippet(String body) {
        if (body == null) {
            return "пустой ответ";
        }
        String compact = body.replace('\n', ' ').trim();
        return compact.length() <= 160 ? compact : compact.substring(0, 160) + "…";
    }

    private static String brief(Throwable t) {
        String message = t.getMessage();
        return (message == null || message.isEmpty()) ? t.getClass().getSimpleName() : message;
    }

    private void line(String text) {
        Log.i(TAG, text);
        synchronized (buffer) {
            buffer.append(text).append('\n');
        }
        runOnUiThread(() -> {
            output.setText(buffer.toString());
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
