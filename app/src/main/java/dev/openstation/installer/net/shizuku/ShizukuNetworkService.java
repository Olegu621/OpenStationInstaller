package dev.openstation.installer.net.shizuku;

import android.content.Context;
import android.content.ContextWrapper;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkRequest;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import dev.openstation.installer.net.DnsWire;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Shizuku user service that runs with the shell UID (2000) and therefore may use the hidden
 * test-network and tethering APIs.
 *
 * <p>This is a port of the reference AliceBridge user service. Every hidden-API access is a
 * reflection call with the same method names, parameter types, executors and callbacks as the
 * reference, because the Android framework classes involved are {@code @SystemApi} and are not
 * part of the public SDK this app compiles against.</p>
 *
 * <p>Order of operations, matching the reference:</p>
 * <ol>
 *   <li>{@code TestNetworkManager.createTunInterface(198.18.77.1/30)}</li>
 *   <li>publish the interface through {@code setupTestNetwork(LinkProperties, true, lifetime)}</li>
 *   <li>{@code TetheringManager.setPreferTestNetworks(true)}</li>
 *   <li>configure the SoftAP and {@code startTethering(TetheringRequest, executor, callback)}</li>
 * </ol>
 *
 * <p>The app process owns the returned TUN descriptor, runs HEV and the local SOCKS/DNS
 * redirect on it, and calls {@link #stop()} (or {@link #destroy()} through Shizuku) to undo
 * everything. All reflection failures are logged at least once.</p>
 */
public final class ShizukuNetworkService extends IShizukuNetwork.Stub {

    private static final String TAG = "OpenStationShizuku";

    /** Address assigned to the test-network TUN; must match the HEV tunnel config. */
    private static final String TUN_ADDRESS = ShizukuNetwork.TUN_ADDRESS + "/30";

    /** Names the local resolver must hijack to {@link ShizukuNetwork#TUNNEL_GATEWAY_IP}. */
    private static final List<String> PROBE_HIJACKED_HOSTS = Arrays.asList(
            "quasar.yandex.net", "quasar.yandex.ru", "scbh.yandex.net");

    private final Context shell;
    private final ConnectivityManager connectivity;
    private final Object tethering;
    private final Object testManager;

    private final ScheduledExecutorService callbacks =
            Executors.newSingleThreadScheduledExecutor();
    private final IBinder lifetime = new Binder();
    private final Set<String> loggedFailures = ConcurrentHashMap.newKeySet();

    private volatile IShizukuNetworkLog logSink;
    private volatile boolean armed;
    private volatile boolean ownsHotspot;
    private volatile boolean stopping;
    private volatile String upstream = "";
    private volatile String iface = "";
    private volatile String failure = "";
    private volatile String previousUpstream = "";
    private volatile long routePendingSince;
    private volatile long routeRevision;
    private volatile String testName = "";
    private volatile String dnsResolver = "";
    /** Wall-clock time the SoftAP was started; bounds the hostapd log window to this run. */
    private volatile long hotspotSince;
    /** Passphrase requested for the SoftAP, the baseline of the readback comparison. */
    private volatile String expectedPassphrase;

    private ConnectivityManager.NetworkCallback networkCallback;
    private IBinder owner;
    private Object testInterface;
    private Object tetherCallback;
    private Network testNetwork;
    private ParcelFileDescriptor tun;

    private final IBinder.DeathRecipient ownerDeath = this::onOwnerDied;

    public ShizukuNetworkService(Context context) throws Exception {
        if (Process.myUid() != 2000 && Process.myUid() != 0) {
            throw new SecurityException("Shizuku shell service required");
        }
        this.shell = shellContext(context);
        this.connectivity = (ConnectivityManager) this.shell.getSystemService(
                ConnectivityManager.class);
        Object tetheringService = this.shell.getSystemService("tethering");
        this.tethering = tetheringService;
        Object testNetworkService = this.shell.getSystemService("test_network");
        this.testManager = testNetworkService;
        if (tetheringService == null || testNetworkService == null) {
            throw new IllegalStateException(
                    "TestNetworkManager/TetheringManager недоступен на этой прошивке");
        }
    }

    // ------------------------------------------------------------------ binder API

    @Override
    public synchronized ParcelFileDescriptor prepare(String dnsResolverAddress,
                                                     IBinder lifetimeBinder,
                                                     IShizukuNetworkLog log) {
        try {
            if (Build.VERSION.SDK_INT < 33) {
                throw new IllegalStateException("Режим Shizuku требует Android 13+");
            }
            validateIpv4(dnsResolverAddress);
            this.logSink = log;
            this.dnsResolver = dnsResolverAddress.trim();
            teardown();
            this.stopping = false;
            this.failure = "";
            this.upstream = "";
            this.routePendingSince = 0L;
            this.previousUpstream = "";
            this.routeRevision++;

            for (String current : tetheredInterfaces()) {
                if (wifi(current)) {
                    throw new IllegalStateException(
                            "Отключите уже работающий хотспот и повторите");
                }
            }

            this.owner = lifetimeBinder;
            lifetimeBinder.linkToDeath(this.ownerDeath, 0);

            LinkAddress[] addresses = {
                    (LinkAddress) LinkAddress.class.getConstructor(String.class)
                            .newInstance(TUN_ADDRESS)
            };
            Object created = this.testManager.getClass()
                    .getMethod("createTunInterface", LinkAddress[].class)
                    .invoke(this.testManager, (Object) addresses);
            this.testInterface = created;
            this.tun = (ParcelFileDescriptor) created.getClass()
                    .getMethod("getFileDescriptor")
                    .invoke(this.testInterface);
            this.testName = (String) this.testInterface.getClass()
                    .getMethod("getInterfaceName")
                    .invoke(this.testInterface);

            CountDownLatch published = new CountDownLatch(1);
            this.networkCallback = new TestNetworkCallback(published);
            this.connectivity.requestNetwork(
                    new NetworkRequest.Builder()
                            .addTransportType(7)          // TRANSPORT_TEST
                            .removeCapability(15)         // NET_CAPABILITY_NOT_VPN
                            .removeCapability(14)         // NET_CAPABILITY_TRUSTED
                            .build(),
                    this.networkCallback);

            LinkProperties linkProperties = new LinkProperties();
            linkProperties.setInterfaceName(this.testName);
            linkProperties.setLinkAddresses(Arrays.asList(addresses));
            linkProperties.setDnsServers(Collections.singletonList(
                    InetAddress.getByName(this.dnsResolver)));
            linkProperties.setMtu(1500);
            this.testManager.getClass()
                    .getMethod("setupTestNetwork", LinkProperties.class, Boolean.TYPE,
                            IBinder.class)
                    .invoke(this.testManager, linkProperties, true, this.lifetime);

            if (!published.await(12L, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Android не опубликовал тестовую сеть");
            }

            this.tethering.getClass()
                    .getMethod("setPreferTestNetworks", Boolean.TYPE)
                    .invoke(this.tethering, true);

            Class<?> eventCallback = Class.forName(
                    "android.net.TetheringManager$TetheringEventCallback");
            this.tetherCallback = Proxy.newProxyInstance(
                    eventCallback.getClassLoader(),
                    new Class<?>[]{eventCallback},
                    this::onTetherEvent);
            this.tethering.getClass()
                    .getMethod("registerTetheringEventCallback", Executor.class,
                            eventCallback)
                    .invoke(this.tethering, this.callbacks, this.tetherCallback);
            return ParcelFileDescriptor.dup(this.tun.getFileDescriptor());
        } catch (Throwable t) {
            teardown();
            throw problem(t);
        }
    }

    private static void invokeSetPassphrase(Class<?> builderClass, Object builder,
                                             String password, int securityType) throws Exception {
        try {
            builderClass.getMethod("setPassphrase", String.class, int.class)
                    .invoke(builder, password, securityType);
            return;
        } catch (NoSuchMethodException ignored) {
            // Try the vendor overloads below.
        }
        try {
            builderClass.getMethod("setPassphrase", String.class, int.class, int.class)
                    .invoke(builder, password, securityType, 0);
            return;
        } catch (NoSuchMethodException ignored) {
            // Try the newer boolean overload below.
        }
        builderClass.getMethod("setPassphrase", String.class, int.class, boolean.class)
                .invoke(builder, password, securityType, false);
    }

    @Override
    public synchronized String startHotspot(String ssid, String password) {
        try {
            if (this.tun == null) {
                throw new IllegalStateException("Сначала подготовьте тестовую сеть");
            }
            for (String current : tetheredInterfaces()) {
                if (wifi(current)) {
                    throw new IllegalStateException(
                            "Отключите уже работающую точку доступа в настройках Android "
                                    + "и повторите");
                }
            }

            Class<?> softApConfiguration = Class.forName(
                    "android.net.wifi.SoftApConfiguration");
            Class<?> softApBuilder = Class.forName(
                    "android.net.wifi.SoftApConfiguration$Builder");
            Object wifi = this.shell.getSystemService("wifi");
            if (wifi == null) {
                throw new IllegalStateException("WifiManager недоступен на этой прошивке");
            }
            Object builder = softApBuilder.getConstructor().newInstance();
            this.expectedPassphrase = password;
            softApBuilder.getMethod("setSsid", String.class).invoke(builder, ssid);
            invokeSetPassphrase(softApBuilder, builder, password, 1); // SECURITY_TYPE_WPA2_PSK
            softApBuilder.getMethod("setBand", Integer.TYPE)
                    .invoke(builder, 1);                      // BAND_2GHZ
            // Optional hardening: some OEM builds enable a client allowlist or an idle
            // auto-shutdown by default, either of which silently refuses the station.
            try {
                softApBuilder.getMethod("setClientControlByUserEnabled", Boolean.TYPE)
                        .invoke(builder, false);
            } catch (Throwable ignored) {
                // Builder method absent on this Android release.
            }
            try {
                softApBuilder.getMethod("setAutoShutdownEnabled", Boolean.TYPE)
                        .invoke(builder, false);
            } catch (Throwable ignored) {
                // Builder method absent on this Android release.
            }
            if (!Boolean.TRUE.equals(wifi.getClass()
                    .getMethod("setSoftApConfiguration", softApConfiguration)
                    .invoke(wifi, softApBuilder.getMethod("build").invoke(builder)))) {
                throw new IllegalStateException("Android отказал в настройке точки доступа");
            }

            Class<?> tetheringRequest = Class.forName(
                    "android.net.TetheringManager$TetheringRequest");
            Class<?> tetheringRequestBuilder = Class.forName(
                    "android.net.TetheringManager$TetheringRequest$Builder");
            Class<?> startCallback = Class.forName(
                    "android.net.TetheringManager$StartTetheringCallback");
            Object request = tetheringRequestBuilder.getMethod("build")
                    .invoke(tetheringRequestBuilder.getConstructor(Integer.TYPE)
                            .newInstance(0));

            CountDownLatch started = new CountDownLatch(1);
            int[] result = {-1};
            Object callback = tetheringCallback(startCallback, result, started);
            this.ownsHotspot = true;
            this.tethering.getClass()
                    .getMethod("startTethering", tetheringRequest, Executor.class,
                            startCallback)
                    .invoke(this.tethering, request, this.callbacks, callback);

            if (!started.await(20L, TimeUnit.SECONDS) || result[0] != 0) {
                throw new IllegalStateException("Ошибка запуска хотспота: " + result[0]);
            }
            this.hotspotSince = System.currentTimeMillis();

            long deadline = SystemClock.elapsedRealtime() + 15000L;
            while (SystemClock.elapsedRealtime() < deadline && this.failure.isEmpty()) {
                for (String current : tetheredInterfaces()) {
                    if (wifi(current)) {
                        this.iface = current;
                    }
                }
                if (!this.iface.isEmpty() && this.testName.equals(this.upstream)) {
                    this.armed = true;
                    break;
                }
                Thread.sleep(200L);
            }
            if (!this.armed) {
                throw new IllegalStateException(this.failure.isEmpty()
                        ? "Android не выбрал тестовую сеть для хотспота"
                        : this.failure);
            }
            long addressDeadline = SystemClock.elapsedRealtime() + 2000L;
            while (hotspotAddress().isEmpty()
                    && SystemClock.elapsedRealtime() < addressDeadline) {
                Thread.sleep(100L);
            }
        } catch (Throwable t) {
            teardown();
            throw problem(t);
        }
        return status();
    }

    @Override
    public String status() {
        try {
            JSONObject json = new JSONObject()
                    .put("uid", Process.myUid())
                    .put("interface", this.iface)
                    .put("address", hotspotAddress())
                    .put("test_interface", this.testName)
                    .put("upstream", this.upstream)
                    .put("ready", this.ownsHotspot && this.testName.equals(this.upstream)
                            && this.failure.isEmpty())
                    .put("error", this.failure)
                    .put("route_pending", this.armed && this.ownsHotspot && !this.stopping
                            && this.upstream.isEmpty() && this.routePendingSince > 0)
                    .put("previous_upstream", this.previousUpstream)
                    .put("route_revision", this.routeRevision);
            // Readback of what Android actually stored for the SoftAP. Some OEM images
            // accept setSoftApConfiguration yet run a different SSID or security type;
            // this is the ground truth the app logs after the hotspot starts.
            try {
                Object wifi = this.shell.getSystemService("wifi");
                Object config = wifi.getClass().getMethod("getSoftApConfiguration")
                        .invoke(wifi);
                if (config != null) {
                    json.put("ap_ssid", config.getClass().getMethod("getSsid").invoke(config));
                    json.put("ap_band", config.getClass().getMethod("getBand").invoke(config));
                    json.put("ap_security",
                            config.getClass().getMethod("getSecurityType").invoke(config));
                    // The AP passphrase itself is secret and must never leave the service:
                    // it is also the station credential. Compare it against what was set and
                    // expose only the boolean match, never the stored value.
                    try {
                        Object stored = config.getClass().getMethod("getPassphrase")
                                .invoke(config);
                        json.put("ap_passphrase_match", stored != null
                                && this.expectedPassphrase != null
                                && this.expectedPassphrase.equals(stored));
                    } catch (Throwable ignored) {
                        // getPassphrase absent or redacted on this image.
                    }
                    try {
                        json.put("ap_hidden",
                                config.getClass().getMethod("getHiddenSsid").invoke(config));
                    } catch (Throwable ignored) {
                        // Getter absent on older releases.
                    }
                    // OEM images occasionally start the AP with a client allowlist or client
                    // control that silently blocks every station; log what is actually set.
                    for (String[] getter : new String[][]{
                            {"getClientControlByUserEnabled", "ap_client_control"},
                            {"getAutoShutdownEnabled", "ap_auto_shutdown"},
                            {"getMacRandomizationEnabled", "ap_mac_randomization"},
                            {"getChannel", "ap_channel"},
                            {"getBssid", "ap_bssid"}}) {
                        try {
                            json.put(getter[1],
                                    config.getClass().getMethod(getter[0]).invoke(config));
                        } catch (Throwable ignored) {
                            // Getter absent on this Android release.
                        }
                    }
                    for (String[] getter : new String[][]{
                            {"getAllowedClientList", "ap_allowed_clients"},
                            {"getBlockedClientList", "ap_blocked_clients"}}) {
                        try {
                            List<?> list = (List<?>) config.getClass()
                                    .getMethod(getter[0]).invoke(config);
                            json.put(getter[1], list == null ? -1 : list.size());
                        } catch (Throwable ignored) {
                            // Getter absent on this Android release.
                        }
                    }
                }
            } catch (Throwable ignored) {
                // getters unavailable on this image; the app treats missing fields as unknown
            }
            // Cheap association counters, read on every status() so the app can baseline
            // them before BLE and diff them when the station refuses: rx > 0 with 0 clients
            // means the station probed the AP but never completed association.
            try {
                if (this.iface != null && !this.iface.isEmpty()) {
                    String statistics = "/sys/class/net/" + this.iface + "/statistics/";
                    json.put("ap_rx_packets", readTextFile(statistics + "rx_packets"));
                    json.put("ap_tx_packets", readTextFile(statistics + "tx_packets"));
                }
            } catch (Throwable ignored) {
                // counters optional
            }
            try {
                Object wifi = this.shell.getSystemService("wifi");
                List<?> clients = (List<?>) wifi.getClass()
                        .getMethod("getConnectedClients").invoke(wifi);
                json.put("clients", clients == null ? -1 : clients.size());
                if (clients != null && !clients.isEmpty()) {
                    // Association without DHCP still shows up here (MAC/IP), unlike neigh.
                    String detail = clients.toString();
                    json.put("client_ids", detail.length() > 300
                            ? detail.substring(0, 300) : detail);
                }
            } catch (Throwable ignored) {
                // shell UID may lack the permission; ip neigh remains the fallback
            }
            return json.toString();
        } catch (Exception e) {
            throw problem(e);
        }
    }

    @Override
    public String neighbors(String iface) {
        if (iface == null || !iface.equals(this.iface)
                || !iface.matches("[a-zA-Z0-9_.-]{1,32}")) {
            throw new SecurityException("Unknown hotspot interface");
        }
        return shell("/system/bin/ip -4 neigh show dev " + iface, 3000L);
    }

    /**
     * Association diagnostics for the running SoftAP. Answers the question every BLE status
     * 2 collapses: did the station ever reach the AP (rx counters, hostapd AP-STA lines), did
     * it associate and get dropped during authentication (deauth reason), or did it never
     * transmit at all (counters unchanged)?
     */
    @Override
    public String apTelemetry() {
        String name = this.iface;
        if (name == null || name.isEmpty() || !name.matches("[a-zA-Z0-9_.-]{1,32}")) {
            throw new SecurityException("Hotspot is not running");
        }
        try {
            JSONObject json = new JSONObject().put("iface", name).put("uid", Process.myUid());
            String statistics = "/sys/class/net/" + name + "/statistics/";
            for (String counter : new String[]{"rx_packets", "tx_packets", "rx_bytes",
                    "tx_bytes", "rx_errors", "tx_errors", "rx_dropped", "tx_dropped"}) {
                json.put("ap_" + counter, readTextFile(statistics + counter));
            }
            json.put("neigh4", shell("/system/bin/ip -4 neigh show dev " + name, 3000L));
            json.put("neigh6", shell("/system/bin/ip -6 neigh show dev " + name, 3000L));
            json.put("link", shell("/system/bin/ip -s link show " + name, 3000L));
            json.put("wifi", windowed(shell("/system/bin/dumpsys wifi", 8000L), 14,
                    "softap", "tether", "openstation"));
            json.put("tethering", windowed(shell("/system/bin/dumpsys tethering", 6000L), 10,
                    "softap", "upstream", "client", "state"));
            // Only this run's hostapd lines matter; a 4000-line window may still reach back
            // into an earlier attempt, and a stale AP-STA-CONNECTED would invert the verdict.
            String log = shell("/system/bin/logcat -d -b all -t 4000", 12000L);
            if (this.hotspotSince > 0) {
                log = sinceLines(log, this.hotspotSince);
            }
            json.put("log", windowed(log, 0,
                    "hostapd", "wpa_supplicant", "ap-sta", "softap", "tethering",
                    "openstation", "wlan1"));
            return json.toString();
        } catch (Exception e) {
            throw problem(e);
        }
    }

    @Override
    public String probe() {
        try {
            if (this.testNetwork == null) {
                throw new IllegalStateException("Нет тестовой сети");
            }
            JSONObject result = new JSONObject().put("uid", Process.myUid());
            JSONArray targets = new JSONArray();
            for (String host : PROBE_HIJACKED_HOSTS) {
                List<String> udp = DnsWire.ipv4Answers(dnsProbe(host, DnsWire.TYPE_A, false));
                List<String> tcp = DnsWire.ipv4Answers(dnsProbe(host, DnsWire.TYPE_A, true));
                String expected = "[" + this.dnsResolver + "]";
                if (!udp.toString().equals(expected) || !tcp.toString().equals(expected)) {
                    throw new IOException("Неверный DNS для " + host + ": UDP=" + udp
                            + ", TCP=" + tcp + "; ожидается " + expected);
                }
                targets.put(new JSONObject().put("name", host)
                        .put("udp", udp.toString()).put("tcp", tcp.toString()));
                if (host.equals("quasar.yandex.net")) {
                    result.put("udp", udp.toString()).put("tcp", tcp.toString());
                }
            }
            for (boolean tcp : new boolean[]{false, true}) {
                byte[] aaaa = dnsProbe("quasar.yandex.net", DnsWire.TYPE_AAAA, tcp);
                if (DnsWire.answerCount(aaaa) != 0) {
                    throw new IOException("Нежелательный IPv6-ответ для quasar (TCP=" + tcp + ")");
                }
                byte[] ordinary = dnsProbe("example.com", DnsWire.TYPE_A, tcp);
                if (DnsWire.ipv4Answers(ordinary).isEmpty()) {
                    throw new IOException("Обычный DNS не работает (TCP=" + tcp + ")");
                }
            }
            Socket socket = new Socket();
            try {
                this.testNetwork.bindSocket(socket);
                socket.connect(new InetSocketAddress(this.dnsResolver, 80), 3000);
                socket.setSoTimeout(5000);
                socket.getOutputStream().write(("HEAD /generate_204 HTTP/1.1\r\n"
                        + "Host: scbh.yandex.net\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                String line = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                return result.put("targets", targets).put("aaaa_empty", true)
                        .put("ordinary_dns", true)
                        .put("http", line == null ? "" : line).toString();
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // the probe result is already decided
                }
            }
        } catch (Throwable t) {
            throw problem(t);
        }
    }

    /** One DNS exchange through the test network (UDP or TCP), returns the reply bytes. */
    private byte[] dnsProbe(String name, int type, boolean tcp) throws Exception {
        byte[] query = dnsQuery((int) (System.nanoTime() & 0xFFFF), name, type);
        if (!tcp) {
            DatagramSocket socket = new DatagramSocket();
            try {
                this.testNetwork.bindSocket(socket);
                socket.setSoTimeout(3000);
                socket.send(new DatagramPacket(query, query.length,
                        InetAddress.getByName(this.dnsResolver), 53));
                byte[] buffer = new byte[1500];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                return Arrays.copyOfRange(packet.getData(), packet.getOffset(),
                        packet.getOffset() + packet.getLength());
            } finally {
                socket.close();
            }
        }
        Socket socket = new Socket();
        try {
            this.testNetwork.bindSocket(socket);
            socket.connect(new InetSocketAddress(this.dnsResolver, 53), 3000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(new byte[]{(byte) (query.length >>> 8), (byte) query.length});
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = in.readUnsignedShort();
            byte[] reply = new byte[length];
            in.readFully(reply);
            return reply;
        } finally {
            socket.close();
        }
    }

    private static byte[] dnsQuery(int id, String name, int type) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write((id >>> 8) & 0xFF);
        out.write(id & 0xFF);
        out.write(0x01); // RD
        out.write(0);
        out.write(0);
        out.write(1); // QDCOUNT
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
        out.write((type >>> 8) & 0xFF);
        out.write(type & 0xFF);
        out.write(0);
        out.write(1); // CLASS IN
        return out.toByteArray();
    }

    @Override
    public synchronized void stop() {
        teardown();
    }

    @Override
    public void destroy() {
        teardown();
        log("Служба Shizuku: destroy");
        this.callbacks.shutdownNow();
        System.exit(0);
    }

    // ------------------------------------------------------------------ teardown

    private synchronized void teardown() {
        this.stopping = true;
        this.armed = false;
        this.routePendingSince = 0L;
        this.routeRevision++;

        if (this.ownsHotspot) {
            try {
                this.tethering.getClass().getMethod("stopTethering", Integer.TYPE)
                        .invoke(this.tethering, 0);
            } catch (Exception e) {
                logFailure("stopTethering", e);
            }
        }
        this.ownsHotspot = false;
        this.iface = "";

        if (this.tetherCallback != null) {
            try {
                this.tethering.getClass()
                        .getMethod("unregisterTetheringEventCallback",
                                Class.forName("android.net.TetheringManager$TetheringEventCallback"))
                        .invoke(this.tethering, this.tetherCallback);
            } catch (Exception e) {
                logFailure("unregisterTetheringEventCallback", e);
            }
        }
        this.tetherCallback = null;

        try {
            this.tethering.getClass()
                    .getMethod("setPreferTestNetworks", Boolean.TYPE)
                    .invoke(this.tethering, false);
        } catch (Exception e) {
            logFailure("setPreferTestNetworks(false)", e);
        }

        if (this.testNetwork != null) {
            try {
                this.testManager.getClass().getMethod("teardownTestNetwork", Network.class)
                        .invoke(this.testManager, this.testNetwork);
            } catch (Exception e) {
                logFailure("teardownTestNetwork", e);
            }
        }
        this.testNetwork = null;

        ConnectivityManager.NetworkCallback callback = this.networkCallback;
        if (callback != null) {
            try {
                this.connectivity.unregisterNetworkCallback(callback);
            } catch (Exception e) {
                logFailure("unregisterNetworkCallback", e);
            }
        }
        this.networkCallback = null;

        if (this.tun != null) {
            try {
                this.tun.close();
            } catch (Exception e) {
                logFailure("close tun", e);
            }
        }
        this.tun = null;
        this.testInterface = null;

        IBinder currentOwner = this.owner;
        if (currentOwner != null) {
            try {
                currentOwner.unlinkToDeath(this.ownerDeath, 0);
            } catch (Exception e) {
                logFailure("unlinkToDeath", e);
            }
            this.owner = null;
        }
    }

    private void onOwnerDied() {
        log("Приложение отключилось от службы Shizuku, сворачиваю сеть");
        teardown();
    }

    // ------------------------------------------------------------------ tethering callbacks

    private Object onTetherEvent(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("toString".equals(name)) {
            return "OpenStation Shizuku tethering";
        }
        if ("equals".equals(name)) {
            return proxy == (args == null || args.length == 0 ? null : args[0]);
        }
        if ("hashCode".equals(name)) {
            return System.identityHashCode(proxy);
        }
        if (!"onUpstreamChanged".equals(name) || proxy != this.tetherCallback) {
            return null;
        }

        Object argument = args == null || args.length == 0 ? null : args[0];
        Network network = argument instanceof Network ? (Network) argument : null;
        LinkProperties linkProperties = network == null
                ? null : this.connectivity.getLinkProperties(network);
        String value;
        if (network == null) {
            value = "";
        } else if (network.equals(this.testNetwork)) {
            value = this.testName;
        } else {
            value = linkProperties == null
                    ? "network:" + network
                    : String.valueOf(linkProperties.getInterfaceName());
        }

        boolean unchanged = value.equals(this.upstream);
        if (!unchanged) {
            this.previousUpstream = this.upstream;
            this.upstream = value;
            this.routeRevision++;
        }
        long revision = this.routeRevision;
        if (!this.upstream.isEmpty()) {
            this.routePendingSince = 0L;
        } else if (this.routePendingSince == 0L) {
            this.routePendingSince = SystemClock.elapsedRealtime();
        }

        if (!unchanged && this.armed && this.ownsHotspot && !this.stopping
                && !this.testName.equals(this.upstream)) {
            if (network == null) {
                this.callbacks.schedule(() -> checkRoutePending(revision), 3L,
                        TimeUnit.SECONDS);
            } else {
                this.failure = "Android сменил маршрут хотспота: " + this.previousUpstream
                        + " → " + this.upstream
                        + ". Точка остановлена для восстановления DNS";
                this.callbacks.execute(this::teardown);
            }
        }
        return null;
    }

    private void checkRoutePending(long revision) {
        if (revision == this.routeRevision && this.armed && this.ownsHotspot
                && !this.stopping && this.upstream.isEmpty()) {
            this.failure = "Маршрут хотспота Shizuku отсутствует более 3 секунд (был "
                    + this.previousUpstream + ")";
            teardown();
        }
    }

    private static Object tetheringCallback(Class<?> callbackClass, int[] result,
                                            CountDownLatch started) {
        return Proxy.newProxyInstance(callbackClass.getClassLoader(),
                new Class<?>[]{callbackClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("onTetheringStarted".equals(name)) {
                        result[0] = 0;
                        started.countDown();
                        return null;
                    }
                    if ("onTetheringFailed".equals(name)) {
                        if (args != null && args.length > 0 && args[0] instanceof Integer) {
                            result[0] = (Integer) args[0];
                        }
                        started.countDown();
                        return null;
                    }
                    if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(name)) {
                        return proxy == (args == null || args.length == 0 ? null : args[0]);
                    }
                    if ("toString".equals(name)) {
                        return "OpenStation Shizuku tethering callback";
                    }
                    return null;
                });
    }

    private final class TestNetworkCallback extends ConnectivityManager.NetworkCallback {

        private final CountDownLatch published;

        TestNetworkCallback(CountDownLatch published) {
            this.published = published;
        }

        private void capture(Network network, LinkProperties linkProperties) {
            if (linkProperties == null
                    || !testName.equals(linkProperties.getInterfaceName())) {
                return;
            }
            testNetwork = network;
            published.countDown();
        }

        @Override
        public void onAvailable(Network network) {
            capture(network, connectivity.getLinkProperties(network));
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            capture(network, linkProperties);
        }

        @Override
        public void onLost(Network network) {
            if (!network.equals(testNetwork) || stopping) {
                return;
            }
            failure = "Тестовая сеть Shizuku потеряна";
            callbacks.execute(ShizukuNetworkService.this::teardown);
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Reads a small kernel attribute; empty string on any failure. sysfs files report a
     * stat size of zero, so {@code Files.readAllBytes} returns nothing for them: read the
     * stream to EOF instead.
     */
    private static String readTextFile(String path) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(64);
            byte[] buffer = new byte[256];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() >= 4096) {
                    break;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Runs a fixed shell command with a timeout; empty string on failure. stdout is drained
     * on a separate thread while the child runs: {@code dumpsys wifi} and {@code logcat}
     * easily fill the pipe buffer, and waiting on the child before reading deadlocks until
     * the timeout kills it with nothing captured.
     */
    private static String shell(String command, long timeoutMs) {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true).start();
            final java.lang.Process running = process;
            final StringBuilder output = new StringBuilder();
            Thread drain = new Thread(() -> {
                try {
                    char[] buffer = new char[4096];
                    int read;
                    try (java.io.Reader reader = new java.io.InputStreamReader(
                            running.getInputStream(), StandardCharsets.UTF_8)) {
                        while ((read = reader.read(buffer)) > 0) {
                            synchronized (output) {
                                if (output.length() < 262144) {
                                    output.append(buffer, 0, read);
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // The child is gone; whatever was captured is still useful.
                }
            }, "sh-drain");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                drain.join(500L);
            } else {
                drain.join(1000L); // EOF follows the child's exit
            }
            String text;
            synchronized (output) {
                text = output.toString();
            }
            // A missing service is a per-image fact, not a diagnostic: drop the error.
            return text.startsWith("Can't find service:") ? "" : text;
        } catch (Exception e) {
            return "";
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /**
     * Keeps only logcat lines at or after {@code since}. Each line starts with
     * {@code MM-DD HH:MM:SS.mmm}; the timestamp prefix sorts lexicographically, so a string
     * comparison is enough (and month wrap-around only misfires across a New Year).
     * Continuation lines without a timestamp are dropped — hostapd lines carry their own.
     */
    private static String sinceLines(String text, long since) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cutoff = new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date(since));
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n")) {
            if (line.length() >= 14 && line.charAt(2) == '-' && line.charAt(5) == ' '
                    && line.substring(0, 14).compareTo(cutoff) >= 0) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    /**
     * Keeps only lines containing one of the lowercase tokens, plus {@code window} following
     * lines per match — {@code dumpsys} section headers carry their values on the next lines.
     * Output is bounded so the binder reply stays small.
     */
    private static String windowed(String text, int window, String... tokens) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder();
        int last = -1;
        for (int i = 0; i < lines.length; i++) {
            String lower = lines[i].toLowerCase(java.util.Locale.ROOT);
            boolean match = false;
            for (String token : tokens) {
                if (lower.contains(token)) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                continue;
            }
            if (out.length() > 0 && i > last + 1) {
                out.append("--\n");
            }
            int end = Math.min(lines.length, i + 1 + window);
            for (int j = Math.max(i, last + 1); j < end; j++) {
                String line = lines[j].trim();
                if (line.isEmpty()) {
                    continue;
                }
                out.append(line).append('\n');
                if (out.length() > 16384) {
                    return out.toString();
                }
            }
            last = end - 1;
        }
        return out.toString();
    }

    private String[] tetheredInterfaces() throws Exception {
        return (String[]) this.tethering.getClass()
                .getMethod("getTetheredIfaces")
                .invoke(this.tethering);
    }

    /**
     * First IPv4 address assigned to the SoftAP interface (the station's DHCP gateway),
     * or an empty string while the address is not available yet.
     */
    private String hotspotAddress() {
        String name = this.iface;
        if (name == null || name.isEmpty()) {
            return "";
        }
        try {
            NetworkInterface networkInterface = NetworkInterface.getByName(name);
            if (networkInterface == null) {
                return "";
            }
            for (InterfaceAddress address : networkInterface.getInterfaceAddresses()) {
                InetAddress inetAddress = address.getAddress();
                if (inetAddress instanceof Inet4Address) {
                    return inetAddress.getHostAddress();
                }
            }
        } catch (Exception e) {
            logFailure("NetworkInterface.getByName(" + name + ")", e);
        }
        return "";
    }

    private static boolean wifi(String name) {
        return name.matches("(?i).*(wlan|wifi|swlan|ap).*");
    }

    private void log(String message) {
        Log.i(TAG, message);
        IShizukuNetworkLog sink = this.logSink;
        if (sink == null) {
            return;
        }
        try {
            sink.log(message);
        } catch (Throwable t) {
            this.logSink = null;
            Log.w(TAG, "log callback failed", t);
        }
    }

    private void logFailure(String action, Throwable t) {
        Throwable cause = t;
        while (cause instanceof InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String key = action + ": " + cause.getClass().getName() + ": " + cause.getMessage();
        if (this.loggedFailures.add(key)) {
            log(action + " не удался: " + key);
        } else {
            Log.w(TAG, action + " failed again", cause);
        }
    }

    private static RuntimeException problem(Throwable t) {
        while (t instanceof InvocationTargetException && t.getCause() != null) {
            t = t.getCause();
        }
        return new IllegalStateException(t.getClass().getSimpleName() + ": "
                + t.getMessage());
    }

    private static void validateIpv4(String value) {
        if (value == null) {
            throw new IllegalArgumentException("DNS resolver is null");
        }
        String[] parts = value.trim().split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException(
                    "DNS resolver must be an IPv4 literal: " + value);
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                throw new IllegalArgumentException(
                        "DNS resolver must be an IPv4 literal: " + value);
            }
            int octet = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException(
                            "DNS resolver must be an IPv4 literal: " + value);
                }
                octet = octet * 10 + (c - '0');
            }
            if (octet > 255) {
                throw new IllegalArgumentException(
                        "DNS resolver must be an IPv4 literal: " + value);
            }
        }
    }

    /**
     * Builds a context that runs as {@code com.android.shell}. Same reflection sequence as
     * the reference: the Shizuku user service receives an app context, but the tethering
     * system services must be resolved through a shell-owned context.
     */
    private static Context shellContext(Context context) throws Exception {
        Context baseContext = context;
        if (baseContext instanceof ContextWrapper) {
            baseContext = ((ContextWrapper) baseContext).getBaseContext();
        }
        Class<?> contextImpl = Class.forName("android.app.ContextImpl");
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Class<?> loadedApk = Class.forName("android.app.LoadedApk");

        Field mainThreadField = contextImpl.getDeclaredField("mMainThread");
        mainThreadField.setAccessible(true);
        Object mainThread = mainThreadField.get(baseContext);

        Context systemContext = (Context) activityThread
                .getDeclaredMethod("getSystemContext")
                .invoke(mainThread);
        Context shellPackage = systemContext.createPackageContext("com.android.shell", 3);

        Field packageInfoField = contextImpl.getDeclaredField("mPackageInfo");
        packageInfoField.setAccessible(true);
        Object packageInfo = packageInfoField.get(shellPackage);

        for (Method method : contextImpl.getDeclaredMethods()) {
            if (!method.getName().equals("createAppContext")) {
                continue;
            }
            Class<?>[] parameters = method.getParameterTypes();
            method.setAccessible(true);
            if (Arrays.equals(parameters,
                    new Class[]{activityThread, loadedApk, String.class})) {
                return (Context) method.invoke(null, mainThread, packageInfo,
                        "com.android.shell");
            }
        }
        Method fallback = contextImpl.getDeclaredMethod("createAppContext",
                activityThread, loadedApk);
        fallback.setAccessible(true);
        return (Context) fallback.invoke(null, mainThread, packageInfo);
    }
}
