package dev.openstation.installer.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * BLE central implementing the Station Max provisioning protocol of
 * "Дом с Алисой" (recovered from the station's {@code centaur-app-launcher}):
 * scan for legacy advertisements carrying manufacturer id 2309 with device type 2,
 * connect, subscribe to the {@code status} characteristic, read {@code deviceId},
 * then write the framed credentials payload to {@code connect} and watch setup
 * status notifications until the station joins the network.
 *
 * <p>Threading: public methods may be called from any thread; all internal state is
 * confined to the main thread (BLE callbacks are posted there), and every
 * {@link BleProvisioningListener} callback is delivered on the main thread.</p>
 */
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
public final class BleProvisioner {

    /** Yandex manufacturer id (0x0905). */
    private static final int MANUFACTURER_ID = 2309;
    /** {@code YandexStation2} / Station Max device type in the advertisement payload. */
    private static final byte STATION_MAX_DEVICE_TYPE = 2;

    private static final UUID SERVICE_CONFIGURATION =
            UUID.fromString("664578b6-c390-42d8-956e-c1ae8b646436");
    private static final UUID CHAR_CONNECT =
            UUID.fromString("f25d4a0d-6266-4254-943e-3e20606f2fa6");
    private static final UUID CHAR_DEVICE_ID =
            UUID.fromString("4276d829-46ce-4ce9-9f30-30dbb9a43724");
    private static final UUID CHAR_STATUS =
            UUID.fromString("9879f69f-510f-4a0c-b500-79de90342997");
    private static final UUID CHAR_WIFI_LIST =
            UUID.fromString("e985aa00-e701-4d5d-96b9-f38ae3d7ee16");
    private static final UUID DESCRIPTOR_CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    /**
     * Which credentials record to send. The station treats the two shapes differently:
     * <ul>
     *   <li>{@link #SHAPE_WPA}: wire type WPA + SSID → direct path; the station builds the
     *       network from the payload and saves it with {@code hidden=true}.</li>
     *   <li>{@link #SHAPE_UNKNOWN}: wire type UNKNOWN + SSID hash → the station looks the
     *       SSID up in its own scan list, takes that entry's security and saves it with
     *       {@code hidden=false}. This is the shape the official app's plaintext fallback
     *       sends ({@code tw2.c(4, …)}), and it needs the station to have seen the AP.</li>
     * </ul>
     */
    public static final int SHAPE_AUTO = -1;
    public static final int SHAPE_WPA = 0;
    public static final int SHAPE_UNKNOWN = 1;

    private static final long SCAN_WINDOW_MS = 20_000L;
    private static final long CONNECT_TIMEOUT_MS = 15_000L;
    private static final long MTU_FALLBACK_MS = 2_000L;
    private static final long DISCOVERY_TIMEOUT_MS = 15_000L;
    private static final long READ_TIMEOUT_MS = 10_000L;
    /** Bound of a single wifiList read (one GATT request). */
    private static final long WIFI_LIST_READ_TIMEOUT_MS = 3_000L;
    /**
     * How long to poll the station's scan list for our SSID before sending credentials.
     * The station re-scans every 30 s and republishes wifiList every 3 s, so a full scan
     * cycle is covered. Seeing the SSID in this list is what makes the UNKNOWN shape
     * usable (the station matches it against its own scan); when it never appears, the
     * WPA direct shape is sent instead and the absent SSID itself is the diagnosis.
     */
    private static final long WIFI_LIST_VISIBILITY_WAIT_MS = 30_000L;
    private static final long WIFI_LIST_POLL_GAP_MS = 2_500L;
    /** Upper bound for reassembling a split wifiList value across GATT reads. */
    private static final int WIFI_LIST_BUFFER_CAP_BYTES = 64 * 1024;
    /**
     * Cadence of the post-write wifiList reads. They keep a record of whether the station
     * still saw the AP while it was trying to join, which separates "the AP vanished from
     * the station's scan" from "it saw the AP and failed to associate".
     */
    private static final long STATUS_WIFI_POLL_GAP_MS = 4_000L;
    private static final long WRITE_TIMEOUT_MS = 20_000L;
    /** 5.5 min; the orchestrator's 5-minute wait owns the user-visible failure message. */
    private static final long OVERALL_TIMEOUT_MS = 330_000L;
    /** Pacing between write chunks; the station's framing is strictly sequential. */
    private static final long CHUNK_GAP_MS = 25L;
    private static final long RETRY_DELAY_MS = 150L;

    /** An advertisement older than this at scan-window end is not trusted for connectGatt(). */
    private static final long ADVERTISEMENT_FRESHNESS_MS = 2_000L;
    /** Short scan used when the last advertisement is stale or after a failed attempt. */
    private static final long REFRESH_SCAN_WINDOW_MS = 4_000L;
    /** Pause between a failed connect attempt and the next fresh scan. */
    private static final long RECONNECT_DELAY_MS = 1_200L;
    /** Connect attempts (each with its own CONNECT_TIMEOUT_MS) before giving up. */
    private static final int MAX_CONNECT_ATTEMPTS = 6;
    /**
     * The timed-out wifiList read stays queued in the Android GATT layer, so the first
     * connect write is rejected with "busy" until that read completes. Wait for the queue
     * with backoff instead of giving up after a single short retry.
     */
    private static final long WRITE_BUSY_DEADLINE_MS = 12_000L;
    private static final long WRITE_BUSY_INITIAL_MS = 250L;
    private static final long WRITE_BUSY_MAX_MS = 2_000L;
    /** Below this RSSI every attempt warns that the station is far from the phone. */
    private static final int WEAK_RSSI_DBM = -80;

    private static final int DEFAULT_MTU = 23;
    private static final int REQUESTED_MTU = 512;
    private static final int MAX_READ_CHUNKS = 32;

    private enum Stage {
        IDLE,
        SCANNING,
        CONNECTING,
        NEGOTIATING_MTU,
        DISCOVERING,
        ENABLING_NOTIFY,
        READING_DEVICE_ID,
        READING_WIFI_LIST,
        WRITING_CONNECT,
        WAITING_STATUS
    }

    private final Context context;
    private final BleProvisioningListener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean running;

    // --- main-thread confined state ---
    private int generation;
    private Stage stage = Stage.IDLE;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private BluetoothGatt gatt;

    private BluetoothDevice bestDevice;
    private int bestRssi = Integer.MIN_VALUE;
    /** SystemClock.elapsedRealtime() of the selected device's last matching advertisement. */
    private long bestSeenAt;

    /** 1-based number of the current scan+connect attempt cycle. */
    private int connectAttempts;
    /** Last non-success GATT status seen, or -1 when the last failure was a timeout. */
    private int lastGattStatus = -1;
    private String lastFailureReason = "";

    private BluetoothGattCharacteristic connectCharacteristic;
    private BluetoothGattCharacteristic statusCharacteristic;
    private BluetoothGattCharacteristic deviceIdCharacteristic;
    private BluetoothGattCharacteristic wifiListCharacteristic;
    private BluetoothGattDescriptor statusCccd;
    private boolean cccdRetried;

    private String ssid = "";
    private String password = "";
    private String xTokenCode = "";
    private boolean provisionedReported;
    /**
     * Whether the station's own scan listed our SSID; null until the wifiList read lands.
     * The orchestrator folds this into its failure verdict: "station cannot see the AP" and
     * "station sees it but does not join" need opposite fixes.
     */
    private volatile Boolean ssidVisible;
    /**
     * Last {@code secure} flag for our SSID from the station's own scan, or null when the
     * list did not carry it. {@code false} means the station classifies the AP as open —
     * the hash path would then build an OPEN network config, so the typed WPA record is
     * the better choice even when the AP is listed.
     */
    private volatile Boolean ssidSecure;
    /** Shape requested by the orchestrator ({@link #SHAPE_AUTO} = pick from visibility). */
    private int requestedShape = SHAPE_AUTO;
    /** Shape actually written in this pass, or {@link #SHAPE_AUTO} if the write never ran. */
    private volatile int chosenShape = SHAPE_AUTO;
    private long wifiListWaitStartedAt;
    private boolean wifiListPollScheduled;
    /** Last raw wifiList payload logged, so repeated polls do not flood the journal. */
    private String lastWifiListText = "";
    /** Reassembles a wifiList value split across several GATT reads (512 + tail). */
    private final ByteArrayOutputStream wifiListReadBuffer = new ByteArrayOutputStream();
    /** Whether wifiList is still polled while the station is joining (post-write). */
    private boolean statusWifiPolling;
    /** Last wifiList payload logged during the join attempt, to log changes only. */
    private String lastStatusWifiListText = "";
    private int statusWifiPollFailures;
    private volatile long lastStatusAt;
    /** SystemClock.elapsedRealtime() when the station acknowledged the connect write. */
    private volatile long connectWriteAckedAt;

    private int mtu = DEFAULT_MTU;

    private List<byte[]> writeChunks;
    private int writeIndex;
    private boolean writeInFlight;
    /** SystemClock.elapsedRealtime() when the connect write sequence first tried to queue. */
    private long writeBusySince;
    private long writeBusyDelay = WRITE_BUSY_INITIAL_MS;
    private int writeBusyRetries;

    private BleFrames.Assembler readAssembler;
    private boolean readActive;
    private int readChunks;

    private Runnable stageTimeout;
    private Runnable overallTimeout;

    public BleProvisioner(Context ctx, BleProvisioningListener listener) {
        if (ctx == null) {
            throw new NullPointerException("ctx");
        }
        if (listener == null) {
            throw new NullPointerException("listener");
        }
        Context appContext = ctx.getApplicationContext();
        this.context = appContext != null ? appContext : ctx;
        this.listener = listener;
    }

    /** True from {@link #start} until the run stops, fails, or is stopped explicitly. */
    public boolean isRunning() {
        return running;
    }

    /**
     * Stops the post-join timers once the station is proven to be on our network by
     * DNS/HTTP traffic, so a slow update cannot turn a joined station into a BLE failure.
     */
    public void confirmJoined() {
        runOnMain(() -> {
            if (!running || provisionedReported) {
                return;
            }
            provisionedReported = true;
            statusWifiPolling = false;
            clearOverallTimeout();
            log("Подключение подтверждено по трафику (DNS/HTTP)");
        });
    }

    /** Whether the last wifiList read listed our SSID; null when it was not read. */
    public Boolean stationSeesSsid() {
        return ssidVisible;
    }

    /** The {@code secure} flag the station published for our SSID; null when unknown. */
    public Boolean stationSsidSecure() {
        return ssidSecure;
    }

    /**
     * Shape written in this pass ({@link #SHAPE_WPA} / {@link #SHAPE_UNKNOWN}), or
     * {@link #SHAPE_AUTO} when the credentials write never happened.
     */
    public int lastCredentialShape() {
        return chosenShape;
    }

    /**
     * Milliseconds between the station's acknowledgement of the connect write and the last
     * setup status, or -1 when either did not happen. The number discriminates the two
     * station failure paths: a hash-path miss reports in well under a second, while a real
     * association attempt burns the station's ~20 s connect timeout.
     */
    public long lastStatusLatencyMs() {
        long ack = connectWriteAckedAt;
        long at = lastStatusAt;
        return ack == 0L || at == 0L || at < ack ? -1L : at - ack;
    }

    /**
     * Starts a provisioning run: scan, connect, subscribe, write credentials, then watch
     * status notifications. Ignored if a run is already active.
     */
    public void start(String ssid, String password, String xTokenCode) {
        start(ssid, password, xTokenCode, SHAPE_AUTO);
    }

    /**
     * Same as {@link #start(String, String, String)} with the credentials shape forced
     * ({@link #SHAPE_WPA} / {@link #SHAPE_UNKNOWN}) or chosen from the station's own scan
     * list ({@link #SHAPE_AUTO}).
     */
    public void start(String ssid, String password, String xTokenCode, int shape) {
        final int requested = shape == SHAPE_WPA || shape == SHAPE_UNKNOWN
                ? shape : SHAPE_AUTO;
        runOnMain(() -> startInternal(ssid, password, xTokenCode, requested));
    }

    /** Stops the run and releases the scan and GATT resources. Safe to call repeatedly. */
    public void stop() {
        // Make isRunning() false immediately even when called off the main thread; the
        // actual teardown is serialized onto the main thread below.
        running = false;
        runOnMain(this::stopInternal);
    }

    // ------------------------------------------------------------------ setup

    private void startInternal(String ssid, String password, String xTokenCode, int shape) {
        if (running) {
            log("start() ignored: provisioning is already running");
            return;
        }
        String cleanSsid = ssid == null ? "" : ssid;
        if (cleanSsid.isEmpty()) {
            log("Cannot start: SSID is empty");
            listener.onError("SSID is required for BLE provisioning",
                    new IllegalArgumentException("empty SSID"));
            return;
        }

        this.ssid = cleanSsid;
        this.password = password == null ? "" : password;
        this.xTokenCode = xTokenCode == null ? "" : xTokenCode;
        this.ssidVisible = null;
        this.ssidSecure = null;
        this.requestedShape = shape;
        this.chosenShape = SHAPE_AUTO;
        this.wifiListWaitStartedAt = 0L;
        this.wifiListPollScheduled = false;
        this.lastWifiListText = "";
        this.wifiListReadBuffer.reset();
        this.statusWifiPolling = false;
        this.lastStatusWifiListText = "";
        this.statusWifiPollFailures = 0;
        this.lastStatusAt = 0L;
        this.connectWriteAckedAt = 0L;

        generation++;
        stage = Stage.IDLE;
        provisionedReported = false;
        mtu = DEFAULT_MTU;
        bestDevice = null;
        bestRssi = Integer.MIN_VALUE;
        bestSeenAt = 0L;
        connectAttempts = 1; // the initial scan + connect is attempt 1
        lastGattStatus = -1;
        lastFailureReason = "";
        running = true;

        log("Starting BLE provisioning for \"" + this.ssid + "\"");
        if (!this.xTokenCode.isEmpty()) {
            log("Carrying the supplied x-token in the credentials (field 6)");
        }

        BluetoothManager manager;
        try {
            manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        } catch (RuntimeException e) {
            fail("BluetoothManager unavailable: " + e.getMessage(), e);
            return;
        }
        if (manager == null) {
            fail("BluetoothManager unavailable on this device", null);
            return;
        }

        try {
            adapter = manager.getAdapter();
        } catch (RuntimeException e) {
            fail("Bluetooth adapter unavailable: " + e.getMessage(), e);
            return;
        }
        if (adapter == null) {
            fail("This device has no Bluetooth adapter", null);
            return;
        }

        try {
            if (!adapter.isEnabled()) {
                fail("Bluetooth is turned off; enable it and retry", null);
                return;
            }
            scanner = adapter.getBluetoothLeScanner();
        } catch (SecurityException e) {
            fail("Bluetooth permission missing (BLUETOOTH_SCAN / BLUETOOTH_CONNECT): "
                    + e.getMessage(), e);
            return;
        }
        if (scanner == null) {
            fail("Bluetooth LE scanner unavailable", null);
            return;
        }

        armOverallTimeout();
        startScan(false);
    }

    private void startScan(boolean refresh) {
        stage = Stage.SCANNING;
        bestDevice = null;
        bestRssi = Integer.MIN_VALUE;
        bestSeenAt = 0L;

        final int gen = generation;
        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                main.post(() -> {
                    if (gen == generation && scanCallback == this
                            && running && stage == Stage.SCANNING) {
                        handleScanResult(result);
                    }
                });
            }

            @Override
            public void onScanFailed(int errorCode) {
                main.post(() -> {
                    if (gen == generation && scanCallback == this
                            && running && stage == Stage.SCANNING) {
                        fail("BLE scan failed: " + scanErrorName(errorCode)
                                + " (" + errorCode + ")", null);
                    }
                });
            }
        };

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();

        try {
            scanner.startScan(null, settings, scanCallback);
        } catch (SecurityException e) {
            fail("Bluetooth scan permission missing: " + e.getMessage(), e);
            return;
        } catch (RuntimeException e) {
            fail("Failed to start BLE scan: " + e.getMessage(), e);
            return;
        }

        long windowMs = refresh ? REFRESH_SCAN_WINDOW_MS : SCAN_WINDOW_MS;
        if (refresh) {
            log("Короткий refresh-скан станции (" + (windowMs / 1000) + " s)");
        } else {
            log("Scanning for Station Max (manufacturer 2309, device type 2) for up to "
                    + (windowMs / 1000) + " s");
        }
        armStageTimeout(windowMs, () -> onScanWindowEnd(refresh));
    }

    private void handleScanResult(ScanResult result) {
        if (result == null) {
            return;
        }
        ScanRecord record = result.getScanRecord();
        if (record == null) {
            return;
        }
        SparseArray<byte[]> manufacturerData = record.getManufacturerSpecificData();
        if (manufacturerData == null) {
            return;
        }
        byte[] data = manufacturerData.get(MANUFACTURER_ID);
        if (data == null || data.length < 1 || data[0] != STATION_MAX_DEVICE_TYPE) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        if (device == null) {
            return;
        }
        int rssi = result.getRssi();
        long now = SystemClock.elapsedRealtime();
        if (bestDevice == null) {
            bestDevice = device;
            bestRssi = rssi;
            bestSeenAt = now;
            log("Candidate " + safeAddress(device) + " RSSI " + rssi + " dBm");
            return;
        }
        if (bestDevice.equals(device)) {
            // Same station: refresh both RSSI and the freshness timestamp.
            bestRssi = rssi;
            bestSeenAt = now;
            return;
        }
        boolean bestStale = now - bestSeenAt > ADVERTISEMENT_FRESHNESS_MS;
        if (rssi > bestRssi || bestStale) {
            // Prefer a stronger candidate, or any fresh one over a stale record
            // (the station may have rotated its advertising address).
            bestDevice = device;
            bestRssi = rssi;
            bestSeenAt = now;
            log("Candidate " + safeAddress(device) + " RSSI " + rssi + " dBm"
                    + (bestStale ? " (заменяет устаревшую запись)" : ""));
        }
    }

    private void onScanWindowEnd(boolean refresh) {
        if (!running || stage != Stage.SCANNING) {
            return;
        }
        clearStageTimeout();
        stopScan();

        if (bestDevice == null) {
            if (!refresh) {
                fail("No Station Max found in range (expected manufacturer data 2309 "
                        + "with device type 2)", null);
                return;
            }
            log("Станция не рекламируется в свежем скане");
            lastFailureReason = "станция не рекламируется";
            stage = Stage.IDLE;
            scheduleNextAttempt(lastFailureReason);
            return;
        }

        long ageMs = SystemClock.elapsedRealtime() - bestSeenAt;
        if (!refresh && ageMs > ADVERTISEMENT_FRESHNESS_MS) {
            log("Последняя реклама станции была " + ageMs
                    + " мс назад; запускаю короткий refresh-скан");
            startScan(true);
            return;
        }
        connectToBestDevice();
    }

    private void connectToBestDevice() {
        stage = Stage.CONNECTING;
        final int gen = generation;
        if (bestRssi < WEAK_RSSI_DBM) {
            log("Слабый RSSI " + bestRssi + " dBm (< " + WEAK_RSSI_DBM
                    + "): поднесите станцию ближе к телефону");
        }
        log("Connecting to " + safeAddress(bestDevice) + " (RSSI " + bestRssi
                + " dBm, попытка " + connectAttempts + "/" + MAX_CONNECT_ATTEMPTS + ")");
        try {
            gatt = bestDevice.connectGatt(context, false,
                    new ProvisioningGattCallback(gen), BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            fail("Bluetooth connect permission missing: " + e.getMessage(), e);
            return;
        } catch (RuntimeException e) {
            fail("connectGatt() failed: " + e.getMessage(), e);
            return;
        }
        if (gatt == null) {
            fail("connectGatt() returned null", null);
            return;
        }
        armStageTimeout(CONNECT_TIMEOUT_MS, () -> {
            if (stage == Stage.CONNECTING) {
                log("Таймаут подключения к станции (" + (CONNECT_TIMEOUT_MS / 1000) + " s)");
                handleConnectFailure(-1);
            }
        });
    }

    // ------------------------------------------------------------- GATT events

    private final class ProvisioningGattCallback extends BluetoothGattCallback {
        private final int gen;

        ProvisioningGattCallback(int gen) {
            this.gen = gen;
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleConnectionStateChange(g, status, newState);
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleMtuChanged(mtu, status);
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleServicesDiscovered(status);
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleDescriptorWrite(descriptor, status);
                }
            });
        }

        /**
         * Android 13+ invokes the new overload for apps targeting SDK 33, while older
         * releases only know this one; the framework calls exactly one of the two.
         */
        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic characteristic,
                                         int status) {
            deliverCharacteristicRead(g, characteristic,
                    characteristic == null ? null : characteristic.getValue(), status);
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic characteristic,
                                         byte[] value, int status) {
            deliverCharacteristicRead(g, characteristic, value, status);
        }

        private void deliverCharacteristicRead(BluetoothGatt g,
                                               BluetoothGattCharacteristic characteristic,
                                               byte[] value, int status) {
            byte[] copy = value == null ? null : value.clone();
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleCharacteristicRead(characteristic, copy, status);
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic characteristic,
                                          int status) {
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleCharacteristicWrite(characteristic, status);
                }
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
            deliverCharacteristicChanged(g, characteristic,
                    characteristic == null ? null : characteristic.getValue());
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic,
                                            byte[] value) {
            deliverCharacteristicChanged(g, characteristic, value);
        }

        private void deliverCharacteristicChanged(BluetoothGatt g,
                                                  BluetoothGattCharacteristic characteristic,
                                                  byte[] value) {
            byte[] copy = value == null ? null : value.clone();
            main.post(() -> {
                if (gen == generation && running && g == gatt) {
                    handleStatusNotification(characteristic, copy);
                }
            });
        }
    }

    private void handleConnectionStateChange(BluetoothGatt g, int status, int newState) {
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            if (stage != Stage.CONNECTING) {
                return;
            }
            clearStageTimeout();
            log("GATT connected" + (status == BluetoothGatt.GATT_SUCCESS
                    ? "" : " (status " + status + ")"));
            stage = Stage.NEGOTIATING_MTU;

            try {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
            } catch (RuntimeException e) {
                log("requestConnectionPriority(BALANCED) failed: " + e.getMessage());
            }

            boolean requested;
            try {
                requested = g.requestMtu(REQUESTED_MTU);
            } catch (SecurityException e) {
                fail("Bluetooth permission lost while requesting MTU: " + e.getMessage(), e);
                return;
            }
            if (!requested) {
                log("requestMtu(" + REQUESTED_MTU + ") rejected; continuing with MTU " + mtu);
                discoverServices();
                return;
            }
            log("Requested MTU " + REQUESTED_MTU);
            armStageTimeout(MTU_FALLBACK_MS, () -> {
                if (stage == Stage.NEGOTIATING_MTU) {
                    log("No MTU response; shortened " + (MTU_FALLBACK_MS / 1000)
                            + " s wait elapsed, continuing with the default MTU " + DEFAULT_MTU);
                    discoverServices();
                }
            });
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            if (stage == Stage.IDLE) {
                return;
            }
            if (provisionedReported) {
                // The station commonly drops the setup link once configuration is done;
                // provisioning already succeeded, so close quietly instead of erroring.
                log("Station disconnected after provisioning; closing the connection");
                stopInternal();
                return;
            }
            if (status != BluetoothGatt.GATT_SUCCESS && isPreConnectStage(stage)) {
                // status 62 (GATT_CONN_FAIL_ESTABLISH) and similar pre-connect failures are
                // often transient: stale advertisement or a non-connectable advertising window.
                handleConnectFailure(status);
                return;
            }
            fail("Station disconnected (GATT status " + status + ")", null);
        }
    }

    /** Stages in which nothing has been written to the station yet, so a retry is safe. */
    private static boolean isPreConnectStage(Stage current) {
        switch (current) {
            case CONNECTING:
            case NEGOTIATING_MTU:
            case DISCOVERING:
            case ENABLING_NOTIFY:
            case READING_DEVICE_ID:
            case READING_WIFI_LIST:
                return true;
            default:
                return false;
        }
    }

    /**
     * Handles a failed pre-connect attempt: tears down this GATT instance, resets all
     * per-connection state, and schedules a fresh scan + connect while attempts remain.
     * Never called once the connect write has started (double provisioning is unsafe).
     */
    private void handleConnectFailure(int gattStatus) {
        if (!running || !isPreConnectStage(stage)) {
            return;
        }
        lastGattStatus = gattStatus;
        lastFailureReason = gattStatus >= 0
                ? "GATT status " + gattStatus : "таймаут подключения";
        clearStageTimeout();
        resetConnectionState();
        stage = Stage.IDLE;
        scheduleNextAttempt(lastFailureReason);
    }

    private void scheduleNextAttempt(String failureReason) {
        if (!running) {
            return;
        }
        if (connectAttempts >= MAX_CONNECT_ATTEMPTS) {
            connectAttemptsExhausted();
            return;
        }
        connectAttempts++;
        long delay = RECONNECT_DELAY_MS + Math.min(2_000L, 500L * (connectAttempts - 1));
        log("Повтор BLE-подключения " + connectAttempts + "/" + MAX_CONNECT_ATTEMPTS
                + " через " + delay + " мс (" + failureReason + ")");
        armStageTimeout(delay, () -> {
            if (running && stage == Stage.IDLE) {
                startScan(true);
            }
        });
    }

    private void connectAttemptsExhausted() {
        String reason;
        if (lastGattStatus >= 0) {
            reason = " (GATT status " + lastGattStatus + ")";
        } else if (!lastFailureReason.isEmpty()) {
            reason = " (" + lastFailureReason + ")";
        } else {
            reason = "";
        }
        fail("BLE: не удалось подключиться к станции" + reason + " после "
                + MAX_CONNECT_ATTEMPTS + " попыток. Поднесите станцию к телефону, проверьте, "
                + "что она в режиме настройки, и повторите", null);
    }

    /**
     * Closes the current GATT instance and clears everything scoped to that connection.
     * Only used before the connect write starts; later stages never retry.
     */
    private void resetConnectionState() {
        BluetoothGatt current = gatt;
        gatt = null;
        if (current != null) {
            try {
                current.disconnect();
            } catch (RuntimeException ignored) {
                // Already disconnected.
            }
            try {
                current.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        mtu = DEFAULT_MTU;
        connectCharacteristic = null;
        statusCharacteristic = null;
        deviceIdCharacteristic = null;
        wifiListCharacteristic = null;
        statusCccd = null;
        cccdRetried = false;
        readActive = false;
        readAssembler = null;
        readChunks = 0;
        writeChunks = null;
        writeIndex = 0;
        writeInFlight = false;
    }

    private void handleMtuChanged(int newMtu, int status) {
        if (stage != Stage.NEGOTIATING_MTU) {
            return;
        }
        clearStageTimeout();
        if (status == BluetoothGatt.GATT_SUCCESS) {
            mtu = Math.max(DEFAULT_MTU, newMtu);
            log("MTU negotiated: " + mtu);
        } else {
            log("MTU request failed (status " + status + "); continuing with MTU " + mtu);
        }
        discoverServices();
    }

    private void discoverServices() {
        if (!running) {
            return;
        }
        stage = Stage.DISCOVERING;
        boolean started;
        try {
            started = gatt.discoverServices();
        } catch (SecurityException e) {
            fail("Bluetooth permission lost during service discovery: " + e.getMessage(), e);
            return;
        } catch (RuntimeException e) {
            fail("discoverServices() failed: " + e.getMessage(), e);
            return;
        }
        if (!started) {
            fail("discoverServices() was rejected", null);
            return;
        }
        log("Discovering GATT services");
        armStageTimeout(DISCOVERY_TIMEOUT_MS,
                () -> fail("Timed out discovering GATT services", null));
    }

    private void handleServicesDiscovered(int status) {
        if (stage != Stage.DISCOVERING) {
            return;
        }
        clearStageTimeout();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            fail("Service discovery failed (status " + status + ")", null);
            return;
        }

        BluetoothGattService service = gatt.getService(SERVICE_CONFIGURATION);
        if (service == null) {
            fail("Station does not expose the configuration service "
                    + SERVICE_CONFIGURATION, null);
            return;
        }
        connectCharacteristic = service.getCharacteristic(CHAR_CONNECT);
        statusCharacteristic = service.getCharacteristic(CHAR_STATUS);
        deviceIdCharacteristic = service.getCharacteristic(CHAR_DEVICE_ID);
        wifiListCharacteristic = service.getCharacteristic(CHAR_WIFI_LIST);

        if (connectCharacteristic == null) {
            fail("Configuration service has no connect characteristic", null);
            return;
        }
        if (statusCharacteristic == null) {
            fail("Configuration service has no status characteristic", null);
            return;
        }
        log("Services discovered");
        if (deviceIdCharacteristic == null) {
            log("deviceId characteristic missing; skipping device id read");
        }
        if (wifiListCharacteristic == null) {
            log("wifiList characteristic missing; skipping the pre-connect read");
        }
        if ((statusCharacteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
            log("status characteristic does not advertise the notify property; trying anyway");
        }

        statusCccd = statusCharacteristic.getDescriptor(DESCRIPTOR_CCCD);
        if (statusCccd == null) {
            fail("status characteristic has no CCCD descriptor; cannot receive setup status", null);
            return;
        }

        cccdRetried = false;
        stage = Stage.ENABLING_NOTIFY;
        boolean notificationsEnabled;
        try {
            notificationsEnabled = gatt.setCharacteristicNotification(statusCharacteristic, true);
        } catch (SecurityException e) {
            fail("Bluetooth permission lost while enabling notifications: " + e.getMessage(), e);
            return;
        }
        if (!notificationsEnabled) {
            log("setCharacteristicNotification() returned false; writing the CCCD anyway");
        }
        writeStatusCccd();
    }

    private void writeStatusCccd() {
        boolean queued;
        try {
            statusCccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            queued = gatt.writeDescriptor(statusCccd);
        } catch (SecurityException e) {
            fail("Bluetooth permission lost while enabling notifications: " + e.getMessage(), e);
            return;
        } catch (RuntimeException e) {
            fail("writeDescriptor() failed: " + e.getMessage(), e);
            return;
        }
        if (!queued) {
            if (!cccdRetried) {
                cccdRetried = true;
                log("CCCD write rejected; retrying once");
                main.postDelayed(() -> {
                    if (running && stage == Stage.ENABLING_NOTIFY) {
                        writeStatusCccd();
                    }
                }, RETRY_DELAY_MS);
                return;
            }
            fail("Could not write the status CCCD descriptor", null);
            return;
        }
        armStageTimeout(WRITE_TIMEOUT_MS,
                () -> fail("Timed out enabling status notifications", null));
    }

    private void handleDescriptorWrite(BluetoothGattDescriptor descriptor, int status) {
        if (stage != Stage.ENABLING_NOTIFY) {
            return;
        }
        if (descriptor == null || !DESCRIPTOR_CCCD.equals(descriptor.getUuid())) {
            return;
        }
        clearStageTimeout();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            if (!cccdRetried) {
                cccdRetried = true;
                log("Enabling notifications failed (status " + status + "); retrying once");
                main.postDelayed(() -> {
                    if (running && stage == Stage.ENABLING_NOTIFY) {
                        writeStatusCccd();
                    }
                }, RETRY_DELAY_MS);
                return;
            }
            fail("Could not enable status notifications (status " + status + ")", null);
            return;
        }
        log("Status notifications enabled");
        readDeviceId();
    }

    // ------------------------------------------------------------- device id

    private void readDeviceId() {
        if (deviceIdCharacteristic == null) {
            readWifiList();
            return;
        }
        stage = Stage.READING_DEVICE_ID;
        readAssembler = new BleFrames.Assembler();
        readActive = true;
        readChunks = 0;
        requestDeviceIdChunk();
    }

    private void requestDeviceIdChunk() {
        if (!running || !readActive) {
            return;
        }
        if (readChunks >= MAX_READ_CHUNKS) {
            log("deviceId read did not complete after " + readChunks
                    + " packets; continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        boolean queued;
        try {
            queued = gatt.readCharacteristic(deviceIdCharacteristic);
        } catch (SecurityException e) {
            log("deviceId read failed (" + e.getMessage() + "); continuing without it");
            proceedAfterDeviceIdRead();
            return;
        } catch (RuntimeException e) {
            log("deviceId read failed (" + e.getMessage() + "); continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        if (!queued) {
            log("deviceId read was rejected; continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        readChunks++;
        armStageTimeout(READ_TIMEOUT_MS, () -> {
            if (stage == Stage.READING_DEVICE_ID) {
                log("deviceId read timed out; continuing without it");
                proceedAfterDeviceIdRead();
            }
        });
    }

    private void handleCharacteristicRead(BluetoothGattCharacteristic characteristic,
                                          byte[] value, int status) {
        if (stage == Stage.READING_WIFI_LIST) {
            handleWifiListRead(characteristic, value, status);
            return;
        }
        if (stage == Stage.WAITING_STATUS) {
            handleStatusWifiListRead(characteristic, value, status);
            return;
        }
        if (stage != Stage.READING_DEVICE_ID || !readActive) {
            return;
        }
        if (characteristic == null || !CHAR_DEVICE_ID.equals(characteristic.getUuid())) {
            return;
        }
        clearStageTimeout();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("deviceId read failed (status " + status + "); continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        if (value == null || value.length == 0) {
            log("deviceId read returned an empty packet; continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        try {
            readAssembler.append(value);
        } catch (IOException | RuntimeException e) {
            log("deviceId framing error (" + e.getMessage() + "); continuing without it");
            proceedAfterDeviceIdRead();
            return;
        }
        if (readAssembler.isComplete()) {
            byte[] payload = readAssembler.payload();
            String deviceId = payload == null
                    ? "" : new String(payload, StandardCharsets.UTF_8).trim();
            log("Station deviceId: " + (deviceId.isEmpty() ? "<empty>" : deviceId));
            proceedAfterDeviceIdRead();
        } else {
            requestDeviceIdChunk();
        }
    }

    /** Leaves the optional deviceId read and moves on to the wifiList read. */
    private void proceedAfterDeviceIdRead() {
        readActive = false;
        readAssembler = null;
        clearStageTimeout();
        if (running && stage == Stage.READING_DEVICE_ID) {
            readWifiList();
        }
    }

    /**
     * Polls wifiList before sending credentials until the station's own scan lists our
     * SSID (or the visibility window expires). Two things depend on this read:
     * <ul>
     *   <li>the station publishes wifiList before it registers its connect listener, so
     *       this read also serializes initialization before the connect frame;</li>
     *   <li>seeing the SSID here is the precondition of the UNKNOWN+hash credentials
     *       shape, which the station resolves against its own scan results.</li>
     * </ul>
     */
    private void readWifiList() {
        if (!running) {
            return;
        }
        if (wifiListCharacteristic == null) {
            log("wifiList characteristic is absent; the shape is "
                    + (requestedShape == SHAPE_UNKNOWN ? "forced UNKNOWN+hash"
                    : requestedShape == SHAPE_WPA ? "forced WPA+SSID"
                    : "WPA+SSID (the default when visibility is unknown)"));
            chooseShapeAndWrite();
            return;
        }
        stage = Stage.READING_WIFI_LIST;
        wifiListWaitStartedAt = SystemClock.elapsedRealtime();
        wifiListPollScheduled = false;
        wifiListReadBuffer.reset();
        log("Читаю wifiList станции: видит ли она «" + ssid + "» (до "
                + (WIFI_LIST_VISIBILITY_WAIT_MS / 1000) + " с)…");
        requestWifiListRead();
    }

    private void requestWifiListRead() {
        if (!running || stage != Stage.READING_WIFI_LIST) {
            return;
        }
        boolean queued;
        try {
            queued = gatt.readCharacteristic(wifiListCharacteristic);
        } catch (SecurityException e) {
            log("wifiList read failed (" + e.getMessage() + "); choosing a shape now");
            finishWifiListWait();
            return;
        } catch (RuntimeException e) {
            log("wifiList read failed (" + e.getMessage() + "); choosing a shape now");
            finishWifiListWait();
            return;
        }
        if (!queued) {
            // Usually a still-queued previous read (its 3 s bound expired locally).
            scheduleNextWifiListPoll("очередь GATT занята");
            return;
        }
        armStageTimeout(WIFI_LIST_READ_TIMEOUT_MS, () -> {
            if (stage == Stage.READING_WIFI_LIST) {
                log("wifiList read timed out after "
                        + (WIFI_LIST_READ_TIMEOUT_MS / 1000) + " s");
                scheduleNextWifiListPoll(null);
            }
        });
    }

    private void scheduleNextWifiListPoll(String why) {
        if (!running || stage != Stage.READING_WIFI_LIST || wifiListPollScheduled) {
            return;
        }
        clearStageTimeout();
        long waited = SystemClock.elapsedRealtime() - wifiListWaitStartedAt;
        if (waited >= WIFI_LIST_VISIBILITY_WAIT_MS) {
            log("wifiList: «" + ssid + "» не появился за "
                    + (waited / 1000) + " с" + (why == null ? "" : " (" + why + ")"));
            finishWifiListWait();
            return;
        }
        wifiListPollScheduled = true;
        main.postDelayed(() -> {
            wifiListPollScheduled = false;
            if (running && stage == Stage.READING_WIFI_LIST) {
                requestWifiListRead();
            }
        }, WIFI_LIST_POLL_GAP_MS);
    }

    private void handleWifiListRead(BluetoothGattCharacteristic characteristic,
                                    byte[] value, int status) {
        if (characteristic == null || !CHAR_WIFI_LIST.equals(characteristic.getUuid())) {
            return;
        }
        if (stage != Stage.READING_WIFI_LIST) {
            return;
        }
        clearStageTimeout();
        boolean visible = false;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("wifiList read failed (status " + status + ")");
        } else if (value == null || value.length == 0) {
            log("wifiList read returned no data");
        } else {
            // The station's scan list may exceed one ATT read (hardware log: 512-byte
            // prefix followed by a 33-byte tail). Accumulate chunks until the JSON array
            // closes, otherwise an SSID in the tail or across the boundary is lost.
            if (wifiListReadBuffer.size() > 0 && looksLikeWifiListStart(value)) {
                wifiListReadBuffer.reset();
            }
            if (wifiListReadBuffer.size() + value.length > WIFI_LIST_BUFFER_CAP_BYTES) {
                wifiListReadBuffer.reset();
            }
            wifiListReadBuffer.write(value, 0, value.length);
            byte[] assembled = wifiListReadBuffer.toByteArray();
            if (!looksLikeCompleteWifiList(assembled)) {
                log("wifiList read chunk (" + value.length + " bytes; всего "
                        + assembled.length + ") — список ещё не закрыт, читаю дальше");
                scheduleNextWifiListPoll(null);
                return;
            }
            wifiListReadBuffer.reset();
            // The station's own scan list: if our AP is absent here, the station cannot see
            // it at all and the join failure is at the radio/scan level, not credentials.
            String text = printable(assembled);
            if (!text.equals(lastWifiListText)) {
                lastWifiListText = text;
                log("wifiList read completed (" + assembled.length + " bytes)");
                log("wifiList: " + text);
            }
            String wanted = this.ssid;
            if (wanted != null && !wanted.isEmpty()) {
                visible = StationWifiList.mentions(assembled, wanted);
                Boolean previous = this.ssidVisible;
                this.ssidVisible = visible;
                if (previous == null || previous != visible) {
                    log(visible
                            ? "wifiList: «" + wanted + "» в сканировании станции есть"
                            : "wifiList: «" + wanted + "» в сканировании станции НЕТ —"
                                    + " станция не видит точку (band/channel/мощность)");
                }
                if (visible) {
                    Boolean secure = StationWifiList.secure(assembled, wanted);
                    this.ssidSecure = secure;
                    if (Boolean.FALSE.equals(secure)) {
                        log("wifiList: станция видит «" + wanted + "» как ОТКРЫТУЮ сеть"
                                + " (secure=false) — hash-путь построил бы OPEN;"
                                + " выберу WPA+SSID (но проверьте, что точка поднята с WPA2)");
                    } else if (Boolean.TRUE.equals(secure)) {
                        log("wifiList: станция видит «" + wanted + "» как защищённую"
                                + " (secure=true)");
                    }
                }
            }
        }
        if (visible) {
            finishWifiListWait();
        } else {
            scheduleNextWifiListPoll(null);
        }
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

    /** True when the reassembled payload ends with the closing bracket of the array. */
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

    /** Stops the visibility polling and sends the connect payload. */
    private void finishWifiListWait() {
        if (!running || stage != Stage.READING_WIFI_LIST) {
            return;
        }
        clearStageTimeout();
        chooseShapeAndWrite();
    }

    private void chooseShapeAndWrite() {
        // A station that lists the AP but marks it open (secure=false) misread the
        // capabilities; the hash path would build an OPEN config from that entry and
        // never associate with our WPA2-PSK AP, so the typed WPA record is the better
        // choice even though the SSID is visible.
        boolean openLooking = Boolean.TRUE.equals(ssidVisible)
                && Boolean.FALSE.equals(ssidSecure);
        int shape;
        if (requestedShape == SHAPE_WPA || requestedShape == SHAPE_UNKNOWN) {
            shape = requestedShape;
        } else if (StationWifiList.preferHashPath(
                Boolean.TRUE.equals(ssidVisible), ssidSecure)) {
            shape = SHAPE_UNKNOWN;
        } else {
            shape = SHAPE_WPA;
        }
        chosenShape = shape;
        log("Форма учётных данных: " + (shape == SHAPE_UNKNOWN
                ? "UNKNOWN+hash (официальный plaintext-путь; станция ищет SSID в своём"
                        + " сканировании, hidden=false)"
                : "WPA+SSID (прямой путь; станция сохраняет сеть с hidden=true)")
                + (requestedShape == SHAPE_AUTO ? "" : " — задана повтором")
                + (Boolean.TRUE.equals(ssidVisible) ? "; SSID виден станции"
                : Boolean.FALSE.equals(ssidVisible) ? "; SSID в wifiList не найден"
                : "; wifiList недоступен")
                + (openLooking && requestedShape == SHAPE_AUTO
                        ? "; станция считает точку открытой — hash-путь дал бы OPEN,"
                                + " выбран WPA+SSID"
                        : ""));
        writeConnectPayload();
    }

    /** Lowercase hex of the first {@code count} bytes, for journal diagnostics. */
    private static String hexHead(byte[] value, int count) {
        StringBuilder out = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            out.append(Character.forDigit((value[i] >> 4) & 0xF, 16));
            out.append(Character.forDigit(value[i] & 0xF, 16));
        }
        return out.toString();
    }

    /** ASCII-safe excerpt of a station payload for the journal. */
    private static String printable(byte[] value) {
        String text = new String(value, 0, Math.min(value.length, 400),
                java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            out.append(c >= 0x20 && c != 0x7F ? c : '.');
        }
        if (value.length > 400) {
            out.append("… (").append(value.length).append(" bytes)");
        }
        return out.toString();
    }

    // ------------------------------------------------------------- credentials

    private void writeConnectPayload() {
        if (!running) {
            return;
        }
        stage = Stage.WRITING_CONNECT;

        if (chosenShape == SHAPE_AUTO) {
            // A forced or visibility-driven choice was never made (e.g. the wifiList
            // characteristic was missing on an older firmware): use the direct shape.
            chosenShape = SHAPE_WPA;
        }
        // Build the record once; the JSON payload literally wraps these bytes, so the
        // "TLV:" journal line below cannot disagree with what the station receives.
        int wireType = chosenShape == SHAPE_UNKNOWN
                ? BleCredentialsCodec.WIFI_TYPE_UNKNOWN : BleCredentialsCodec.WIFI_TYPE_WPA;
        byte[] record;
        byte[] payload;
        try {
            record = BleCredentialsCodec.tlvRecord(ssid, password, xTokenCode, wireType);
            payload = BleCredentialsCodec.plaintextJsonForRecord(record)
                    .getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            fail("Failed to encode Wi-Fi credentials: " + e.getMessage(), e);
            return;
        }
        if (payload == null || payload.length == 0) {
            fail("Encoded credentials payload is empty", null);
            return;
        }
        // Pin the wire type and the record head in the journal, so a hardware run proves
        // which record the station received without re-deriving it (gate-20 regressions
        // were silent: the shape name and the byte disagreed). Only the type/hash or the
        // SSID length are shown — never the password or the token.
        log("TLV: wire-тип " + wireType + " ("
                + (wireType == BleCredentialsCodec.WIFI_TYPE_UNKNOWN ? "UNKNOWN" : "WPA")
                + "), запись " + record.length + " Б, начало "
                + hexHead(record, Math.min(record.length, 3)));

        // ATT writes carry mtu-3 value bytes and the frame header is 5 of them, so an
        // MTU below 9 cannot carry a single payload byte (unreachable in practice: the
        // connection code floors the negotiated MTU at 23).
        if (mtu < 9) {
            fail("Negotiated ATT MTU " + mtu + " is too small to frame credentials", null);
            return;
        }
        // ATT write requests carry at most mtu-3 value bytes. BleFrames counts the
        // 5-byte frame header inside its mtu argument, so hand it the ATT ceiling.
        int frameMtu = mtu - 3;

        List<byte[]> chunks;
        try {
            chunks = BleFrames.encode(payload, frameMtu);
        } catch (RuntimeException e) {
            fail("Failed to frame credentials for frame MTU " + frameMtu + ": "
                    + e.getMessage(), e);
            return;
        }
        if (chunks == null || chunks.isEmpty()) {
            fail("Framing produced no write chunks", null);
            return;
        }

        writeChunks = chunks;
        writeIndex = 0;
        writeInFlight = false;
        writeBusySince = SystemClock.elapsedRealtime();
        writeBusyDelay = WRITE_BUSY_INITIAL_MS;
        writeBusyRetries = 0;
        log("Writing connect payload (" + payload.length + " bytes in " + chunks.size()
                + (chunks.size() == 1 ? " chunk" : " chunks") + ", ATT MTU " + mtu
                + ", frame MTU " + frameMtu + ")");
        writeNextChunk();
    }

    private void writeNextChunk() {
        if (!running || stage != Stage.WRITING_CONNECT || writeInFlight) {
            return;
        }
        if (writeChunks == null || writeIndex >= writeChunks.size()) {
            onConnectWriteComplete();
            return;
        }
        byte[] chunk = writeChunks.get(writeIndex);
        connectCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        connectCharacteristic.setValue(chunk);

        boolean queued;
        try {
            queued = gatt.writeCharacteristic(connectCharacteristic);
        } catch (SecurityException e) {
            fail("Bluetooth permission lost while writing credentials: " + e.getMessage(), e);
            return;
        } catch (RuntimeException e) {
            fail("writeCharacteristic() failed: " + e.getMessage(), e);
            return;
        }
        if (!queued) {
            retryChunkOrFail("writeCharacteristic() rejected chunk "
                    + (writeIndex + 1) + "/" + writeChunks.size());
            return;
        }
        if (writeBusyRetries > 0) {
            log("ATT queue freed after " + (SystemClock.elapsedRealtime() - writeBusySince)
                    + " ms (" + writeBusyRetries + " retries); chunk "
                    + (writeIndex + 1) + "/" + writeChunks.size() + " queued");
        }
        writeInFlight = true;
        armStageTimeout(WRITE_TIMEOUT_MS, () -> fail("Timed out writing chunk "
                + (writeIndex + 1) + "/" + writeChunks.size(), null));
    }

    private void handleCharacteristicWrite(BluetoothGattCharacteristic characteristic, int status) {
        if (stage != Stage.WRITING_CONNECT || !writeInFlight) {
            return;
        }
        if (characteristic == null || !CHAR_CONNECT.equals(characteristic.getUuid())) {
            return;
        }
        clearStageTimeout();
        writeInFlight = false;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            // The station may already have consumed this chunk before the stack reported
            // the failure, and its length-framed assembler is not idempotent: a re-sent
            // chunk either duplicates payload bytes or opens a new session whose first
            // byte is not a valid frame header. End the run instead of risking a corrupt
            // frame or a spurious error notification.
            fail("Write of chunk " + (writeIndex + 1) + "/" + writeChunks.size()
                    + " failed (status " + status + "); aborting to keep the station's"
                    + " frame consistent", null);
            return;
        }
        writeIndex++;
        if (writeIndex >= writeChunks.size()) {
            onConnectWriteComplete();
        } else {
            main.postDelayed(() -> {
                if (running && stage == Stage.WRITING_CONNECT) {
                    writeNextChunk();
                }
            }, CHUNK_GAP_MS);
        }
    }

    /**
     * Waits out a definite local rejection ({@code writeCharacteristic()} returned false,
     * so nothing was sent). The usual cause is the Android GATT layer still carrying the
     * timed-out wifiList read: the queue frees when that read finally completes, often a
     * few seconds later. Retries back off until the deadline; a failed or timed-out write
     * callback is still never retried, because the station may already have consumed the
     * chunk and its length-framed assembler cannot discard a duplicate.
     */
    private void retryChunkOrFail(String reason) {
        if (!running || stage != Stage.WRITING_CONNECT) {
            return;
        }
        long waited = SystemClock.elapsedRealtime() - writeBusySince;
        if (waited + writeBusyDelay > WRITE_BUSY_DEADLINE_MS) {
            fail(reason + "; the ATT queue stayed busy for " + (WRITE_BUSY_DEADLINE_MS / 1000)
                    + " s (" + writeBusyRetries + " retries): the pending GATT read never"
                    + " completed", null);
            return;
        }
        writeBusyRetries++;
        writeInFlight = false;
        long delay = writeBusyDelay;
        writeBusyDelay = Math.min(writeBusyDelay * 2L, WRITE_BUSY_MAX_MS);
        log(reason + "; ATT queue busy after " + waited + " ms, retry "
                + writeBusyRetries + " in " + delay + " ms");
        main.postDelayed(() -> {
            if (running && stage == Stage.WRITING_CONNECT) {
                writeNextChunk();
            }
        }, delay);
    }

    private void onConnectWriteComplete() {
        clearStageTimeout();
        writeInFlight = false;
        connectWriteAckedAt = SystemClock.elapsedRealtime();
        stage = Stage.WAITING_STATUS;
        log("Connect payload acknowledged (" + (chosenShape == SHAPE_UNKNOWN
                ? "UNKNOWN+hash" : "WPA+SSID") + "); waiting for setup status notifications");
        // Keep watching the station's own scan list while it joins: the last list logged
        // during the join attempt is the evidence for what the station saw at that moment.
        if (wifiListCharacteristic != null) {
            statusWifiPolling = true;
            lastStatusWifiListText = lastWifiListText;
            statusWifiPollFailures = 0;
            scheduleStatusWifiPoll(STATUS_WIFI_POLL_GAP_MS);
        }
    }

    /** Schedules the next post-write wifiList read; each read schedules the following one. */
    private void scheduleStatusWifiPoll(long delayMs) {
        if (!running || stage != Stage.WAITING_STATUS || !statusWifiPolling) {
            return;
        }
        final int gen = generation;
        main.postDelayed(() -> {
            if (gen != generation || !running || stage != Stage.WAITING_STATUS
                    || !statusWifiPolling) {
                return;
            }
            BluetoothGatt current = gatt;
            BluetoothGattCharacteristic wifiList = wifiListCharacteristic;
            if (current == null || wifiList == null) {
                statusWifiPolling = false;
                return;
            }
            boolean queued;
            try {
                queued = current.readCharacteristic(wifiList);
            } catch (RuntimeException e) {
                queued = false;
            }
            if (!queued) {
                statusWifiPollFailures++;
                if (statusWifiPollFailures <= 2) {
                    log("wifiList во время подключения занят; повтор через "
                            + (STATUS_WIFI_POLL_GAP_MS / 1000) + " с");
                }
            }
            scheduleStatusWifiPoll(STATUS_WIFI_POLL_GAP_MS);
        }, delayMs);
    }

    /**
     * Logs wifiList changes while the station is joining. This is diagnostic only: the
     * station's join runs on its own, and a failed read never alters the run.
     */
    private void handleStatusWifiListRead(BluetoothGattCharacteristic characteristic,
                                          byte[] value, int status) {
        if (!statusWifiPolling) {
            return;
        }
        if (characteristic == null || !CHAR_WIFI_LIST.equals(characteristic.getUuid())) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            statusWifiPollFailures++;
            if (statusWifiPollFailures <= 2) {
                log("wifiList во время подключения не прочитался (status " + status + ")");
            }
            return;
        }
        if (value == null || value.length == 0) {
            return;
        }
        String text = printable(value);
        if (text.equals(lastStatusWifiListText)) {
            return;
        }
        lastStatusWifiListText = text;
        Boolean visible = ssid == null || ssid.isEmpty()
                ? null : StationWifiList.mentions(value, ssid);
        log("wifiList во время попытки подключения (" + value.length + " bytes): " + text);
        if (visible != null) {
            log("wifiList: «" + ssid + "» " + (visible
                    ? "станция всё ещё видит в своём сканировании"
                    : "ПРОПАЛ из сканирования станции во время подключения"));
        }
    }

    // ------------------------------------------------------------- status watch

    private void handleStatusNotification(BluetoothGattCharacteristic characteristic, byte[] value) {
        if (characteristic == null || !CHAR_STATUS.equals(characteristic.getUuid())) {
            return;
        }
        if (value == null || value.length == 0) {
            return;
        }
        String json = new String(value, StandardCharsets.UTF_8).trim();

        int code;
        try {
            code = SetupStatus.parse(json);
        } catch (RuntimeException e) {
            log("Ignoring malformed status notification \"" + json + "\": " + e.getMessage());
            return;
        }
        if (code < 0) {
            log("Ignoring unrecognised status notification \"" + json + "\"");
            return;
        }

        String name = SetupStatus.name(code);
        if (name == null) {
            name = "UNKNOWN";
        }
        // Elapsed timing is the primary way to tell the station's two failure paths apart:
        // a hash-path miss (SSID not in the station's scan) fails within a second, while a
        // real association attempt burns the station's ~20 s connect timeout.
        long now = SystemClock.elapsedRealtime();
        long sinceAck = connectWriteAckedAt == 0L ? -1L : now - connectWriteAckedAt;
        long sincePrevious = lastStatusAt == 0L ? -1L : now - lastStatusAt;
        lastStatusAt = now;
        log("Station status " + code + " (" + name + ")"
                + (sinceAck >= 0L ? ", +" + sinceAck + " ms после записи" : "")
                + (sincePrevious >= 0L ? ", +" + sincePrevious + " ms после предыдущего" : ""));
        listener.onStatus(code, name);
        if (!running) {
            return;
        }

        if (SetupStatus.isTerminalSuccess(code)) {
            if (!provisionedReported) {
                provisionedReported = true;
                statusWifiPolling = false;
                clearOverallTimeout();
                log("Provisioning complete: station joined \"" + ssid + "\"");
                listener.onProvisioned(ssid);
            }
            return;
        }

        if (SetupStatus.isError(code)) {
            fail("Station reported error status " + code + " (" + name + ")", null);
        }
    }

    // ------------------------------------------------------------------ teardown

    private void fail(String message, Throwable t) {
        if (!running) {
            return;
        }
        running = false;
        generation++;
        clearTimers();
        cleanupBle();
        stage = Stage.IDLE;
        log(message);
        listener.onError(message, t);
    }

    private void stopInternal() {
        boolean hadResources = scanner != null || gatt != null || stage != Stage.IDLE;
        running = false;
        generation++;
        clearTimers();
        cleanupBle();
        stage = Stage.IDLE;
        if (hadResources) {
            log("BLE provisioning stopped");
        }
    }

    private void cleanupBle() {
        ScanCallback callback = scanCallback;
        BluetoothLeScanner leScanner = scanner;
        scanCallback = null;
        scanner = null;
        if (callback != null && leScanner != null) {
            try {
                leScanner.stopScan(callback);
            } catch (RuntimeException ignored) {
                // Adapter off or permission revoked: nothing left to stop.
            }
        }

        resetConnectionState();

        bestDevice = null;
        bestRssi = Integer.MIN_VALUE;
        bestSeenAt = 0L;
    }

    private void stopScan() {
        ScanCallback callback = scanCallback;
        scanCallback = null;
        if (callback != null && scanner != null) {
            try {
                scanner.stopScan(callback);
            } catch (RuntimeException ignored) {
                // Adapter off or permission revoked.
            }
        }
    }

    // ------------------------------------------------------------------- timers

    private void armStageTimeout(long delayMs, Runnable onTimeout) {
        clearStageTimeout();
        final int gen = generation;
        stageTimeout = () -> {
            if (gen != generation || !running) {
                return;
            }
            stageTimeout = null;
            onTimeout.run();
        };
        main.postDelayed(stageTimeout, delayMs);
    }

    private void clearStageTimeout() {
        if (stageTimeout != null) {
            main.removeCallbacks(stageTimeout);
            stageTimeout = null;
        }
    }

    private void armOverallTimeout() {
        final int gen = generation;
        overallTimeout = () -> {
            if (gen != generation || !running) {
                return;
            }
            overallTimeout = null;
            fail("BLE provisioning timed out after " + (OVERALL_TIMEOUT_MS / 1000) + " s", null);
        };
        main.postDelayed(overallTimeout, OVERALL_TIMEOUT_MS);
    }

    private void clearOverallTimeout() {
        if (overallTimeout != null) {
            main.removeCallbacks(overallTimeout);
            overallTimeout = null;
        }
    }

    private void clearTimers() {
        clearStageTimeout();
        clearOverallTimeout();
    }

    // ------------------------------------------------------------------ helpers

    private void log(String line) {
        listener.onLog(line);
    }

    private void runOnMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            main.post(action);
        }
    }

    private static String safeAddress(BluetoothDevice device) {
        try {
            return device.getAddress();
        } catch (SecurityException e) {
            return "<address unavailable>";
        }
    }

    private static String scanErrorName(int errorCode) {
        switch (errorCode) {
            case ScanCallback.SCAN_FAILED_ALREADY_STARTED:
                return "already started";
            case ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED:
                return "application registration failed";
            case ScanCallback.SCAN_FAILED_INTERNAL_ERROR:
                return "internal error";
            case ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED:
                return "feature unsupported";
            case ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES:
                return "out of hardware resources";
            case ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY:
                return "scanning too frequently";
            default:
                return "unknown error";
        }
    }
}
