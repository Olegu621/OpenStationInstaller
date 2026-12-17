package dev.openstation.installer.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Privileged helper executed as root through {@code app_process}:
 *
 * <pre>
 * CLASSPATH=&lt;apk&gt; /system/bin/app_process /system/bin \
 *     dev.openstation.installer.net.HotspotShell start &lt;ssid&gt; &lt;password&gt;
 * </pre>
 *
 * <p>Commands:</p>
 * <ul>
 *   <li>{@code start <ssid> <password>} — stops any previous tethering session, configures a
 *       2.4 GHz WPA2 SoftAP, starts tethering and prints {@code TETHERED_IFACE=<name>}.</li>
 *   <li>{@code stop} — stops tethering and prints {@code TETHERING_STOPPED}.</li>
 *   <li>{@code interfaces} — prints one {@code TETHERED_IFACE=<name>} per tethered iface.</li>
 * </ul>
 *
 * <p>All framework calls that changed shape across Android releases are reflective, so the
 * same APK works on Android 9 through 14. Android 11+ uses {@code TetheringManager} and
 * {@code SoftApConfiguration}; Android 9/10 fall back to the legacy {@code ConnectivityManager}
 * / {@code WifiManager} interfaces.</p>
 */
public final class HotspotShell {

    /** TetheringManager.TETHERING_WIFI / ConnectivityManager.TETHERING_WIFI. */
    private static final int TETHERING_WIFI = 0;

    /** Any name that denotes a Wi-Fi access point rather than USB/Bluetooth/Ethernet. */
    private static final String WLAN_IFACE_REGEX = "(?i).*(wlan|wifi|swlan|ap).*";

    private static final String TETHERED_IFACE_PREFIX = "TETHERED_IFACE=";

    private static final long POLL_INTERVAL_MS = 250;
    private static final long STOP_TIMEOUT_MS = 10_000;
    private static final long IFACE_TIMEOUT_MS = 15_000;
    /**
     * Hard bound for the whole start command so a stuck tethering callback cannot orphan
     * app_process. Kept below HotspotController.START_TIMEOUT_SECONDS so the helper exits
     * from inside its own timeout before RootShell gives up on su.
     */
    private static final long START_WATCHDOG_MS = 40_000;

    private HotspotShell() {
    }

    private interface StartListener {
        void onStarted();

        void onFailed(int code);
    }

    private interface Backend {
        void configure(String ssid, String password) throws Exception;

        void startTethering(StartListener listener) throws Exception;

        void stopTethering() throws Exception;

        List<String> tetheredIfaces() throws Exception;
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();

            if (args == null || args.length < 1) {
                throw new IllegalArgumentException(
                        "usage: HotspotShell start <ssid> <password> | stop | interfaces");
            }

            Context context = systemContext();
            Backend backend = createBackend(context);
            switch (args[0]) {
                case "interfaces":
                    printInterfaces(backend);
                    System.exit(0);
                    return;
                case "stop":
                    stop(backend);
                    System.exit(0);
                    return;
                case "start":
                    if (args.length < 3) {
                        throw new IllegalArgumentException(
                                "usage: HotspotShell start <ssid> <password>");
                    }
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        System.err.println("HOTSPOT_TIMEOUT after " + START_WATCHDOG_MS + " ms");
                        System.err.flush();
                        System.exit(3);
                    }, START_WATCHDOG_MS);
                    start(backend, args[1], args[2]);
                    Looper.loop();
                    return;
                default:
                    throw new IllegalArgumentException("unknown command: " + args[0]);
            }
        } catch (Throwable error) {
            report(error);
            System.exit(3);
        }
    }

    // ------------------------------------------------------------------------------------
    // Command flows
    // ------------------------------------------------------------------------------------

    private static void printInterfaces(Backend backend) throws Exception {
        for (String iface : backend.tetheredIfaces()) {
            System.out.println(TETHERED_IFACE_PREFIX + iface);
        }
        System.out.flush();
    }

    private static void stop(Backend backend) throws Exception {
        backend.stopTethering();
        if (!awaitNoWlanIface(backend, STOP_TIMEOUT_MS)) {
            throw new IllegalStateException(
                    "tethering did not stop within " + STOP_TIMEOUT_MS + " ms");
        }
        System.out.println("TETHERING_STOPPED");
        System.out.flush();
    }

    private static void start(Backend backend, String ssid, String password) throws Exception {
        backend.stopTethering();
        if (!awaitNoWlanIface(backend, STOP_TIMEOUT_MS)) {
            throw new IllegalStateException(
                    "previous hotspot did not stop within " + STOP_TIMEOUT_MS + " ms");
        }

        backend.configure(ssid, password);
        System.out.println("HOTSPOT_CONFIGURED_2GHZ");
        System.out.flush();

        backend.startTethering(new StartListener() {
            @Override
            public void onStarted() {
                System.out.println("TETHERING_STARTED");
                System.out.flush();

                String iface = awaitWlanIface(backend, IFACE_TIMEOUT_MS);
                if (iface == null) {
                    report(new IllegalStateException(
                            "tethering started but no wlan interface appeared within "
                                    + IFACE_TIMEOUT_MS + " ms"));
                    System.exit(3);
                    return;
                }

                System.out.println(TETHERED_IFACE_PREFIX + iface);
                System.out.flush();
                System.exit(0);
            }

            @Override
            public void onFailed(int code) {
                System.err.println("TETHERING_FAILED code=" + code);
                System.err.flush();
                System.exit(2);
            }
        });
    }

    private static boolean awaitNoWlanIface(Backend backend, long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            if (!hasWlanIface(backend)) {
                return true;
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                return false;
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
    }

    private static String awaitWlanIface(Backend backend, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            try {
                for (String iface : backend.tetheredIfaces()) {
                    if (iface.matches(WLAN_IFACE_REGEX)) {
                        return iface;
                    }
                }
            } catch (Exception ignored) {
                // Tethering may be mid-transition; keep polling until the deadline.
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                return null;
            }
            SystemClock.sleep(POLL_INTERVAL_MS);
        }
    }

    private static boolean hasWlanIface(Backend backend) throws Exception {
        for (String iface : backend.tetheredIfaces()) {
            if (iface.matches(WLAN_IFACE_REGEX)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------------------
    // Backend selection
    // ------------------------------------------------------------------------------------

    private static Backend createBackend(Context context) throws Exception {
        try {
            Class<?> tetheringClass = Class.forName("android.net.TetheringManager");
            Object service = context.getSystemService("tethering");
            if (service != null && tetheringClass.isInstance(service)) {
                return new ModernBackend(context, service, tetheringClass);
            }
        } catch (ClassNotFoundException ignored) {
            // Android 9/10 have no TetheringManager; use the legacy tethering API.
        }
        return new LegacyBackend(context);
    }

    /** Android 11+ (API 30): TetheringManager + SoftApConfiguration. */
    private static final class ModernBackend implements Backend {

        private final Context context;
        private final Object tetheringService;
        private final Class<?> tetheringClass;
        private final Method getIfacesMethod;
        private final Method stopMethod;

        ModernBackend(Context context, Object tetheringService, Class<?> tetheringClass)
                throws Exception {
            this.context = context;
            this.tetheringService = tetheringService;
            this.tetheringClass = tetheringClass;
            this.getIfacesMethod = tetheringClass.getMethod("getTetheredIfaces");
            this.stopMethod = tetheringClass.getMethod("stopTethering", int.class);
        }

        @Override
        public void configure(String ssid, String password) throws Exception {
            configureSoftAp(context, ssid, password);
        }

        @Override
        public void startTethering(final StartListener listener) throws Exception {
            Class<?> callbackClass = Class.forName(
                    "android.net.TetheringManager$StartTetheringCallback");
            Method startMethod = tetheringClass.getMethod(
                    "startTethering", int.class, Executor.class, callbackClass);

            InvocationHandler handler = (proxy, method, methodArgs) -> {
                String name = method.getName();
                if ("onTetheringStarted".equals(name)) {
                    listener.onStarted();
                    return null;
                }
                if ("onTetheringFailed".equals(name)) {
                    listener.onFailed(intArg(methodArgs));
                    return null;
                }
                if ("toString".equals(name)) {
                    return "OpenStationTetheringCallback";
                }
                if ("hashCode".equals(name)) {
                    return System.identityHashCode(proxy);
                }
                if ("equals".equals(name)) {
                    return methodArgs != null && methodArgs.length > 0 && proxy == methodArgs[0];
                }
                return null;
            };

            Object callback = Proxy.newProxyInstance(
                    callbackClass.getClassLoader(), new Class<?>[]{callbackClass}, handler);
            Executor executor = Runnable::run;
            startMethod.invoke(tetheringService, TETHERING_WIFI, executor, callback);
        }

        @Override
        public void stopTethering() throws Exception {
            stopMethod.invoke(tetheringService, TETHERING_WIFI);
        }

        @Override
        public List<String> tetheredIfaces() throws Exception {
            return asList((String[]) getIfacesMethod.invoke(tetheringService));
        }
    }

    /** Android 9/10: WifiConfiguration + WifiManager.setWifiApEnabled + ConnectivityManager. */
    private static final class LegacyBackend implements Backend {

        private final WifiManager wifiManager;
        private final ConnectivityManager connectivityManager;
        private final Method getIfacesMethod;
        private final Method stopMethod;
        private WifiConfiguration apConfig;

        LegacyBackend(Context context) throws Exception {
            this.wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            this.connectivityManager =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (wifiManager == null || connectivityManager == null) {
                throw new IllegalStateException("Wi-Fi/connectivity services unavailable");
            }
            Class<?> connectivityClass = Class.forName("android.net.ConnectivityManager");
            this.getIfacesMethod = connectivityClass.getMethod("getTetheredIfaces");
            this.stopMethod = connectivityClass.getMethod("stopTethering", int.class);
        }

        @Override
        public void configure(String ssid, String password) throws Exception {
            WifiConfiguration config = new WifiConfiguration();
            config.SSID = quoteWifiString(ssid);
            config.preSharedKey = quoteWifiString(password);
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK);
            config.hiddenSSID = false;
            setApBand2Ghz(config);

            Method setConfigMethod = WifiManager.class.getMethod(
                    "setWifiApConfiguration", WifiConfiguration.class);
            Object accepted = setConfigMethod.invoke(wifiManager, config);
            if (!(accepted instanceof Boolean) || !((Boolean) accepted)) {
                throw new IllegalStateException("WifiManager rejected the SoftAP configuration");
            }
            this.apConfig = config;
        }

        @Override
        public void startTethering(StartListener listener) throws Exception {
            if (apConfig == null) {
                throw new IllegalStateException("configure() was not called before start");
            }
            Method setEnabledMethod = WifiManager.class.getMethod(
                    "setWifiApEnabled", WifiConfiguration.class, boolean.class);
            Object enabled = setEnabledMethod.invoke(wifiManager, apConfig, true);
            if (enabled instanceof Boolean && (Boolean) enabled) {
                listener.onStarted();
            } else {
                listener.onFailed(-1);
            }
        }

        @Override
        public void stopTethering() throws Exception {
            stopMethod.invoke(connectivityManager, TETHERING_WIFI);
            try {
                Method setEnabledMethod = WifiManager.class.getMethod(
                        "setWifiApEnabled", WifiConfiguration.class, boolean.class);
                setEnabledMethod.invoke(wifiManager, null, false);
            } catch (Exception ignored) {
                // Not available on every legacy build; stopTethering above is the primary path.
            }
        }

        @Override
        public List<String> tetheredIfaces() throws Exception {
            return asList((String[]) getIfacesMethod.invoke(connectivityManager));
        }
    }

    // ------------------------------------------------------------------------------------
    // SoftAP configuration
    // ------------------------------------------------------------------------------------

    private static void configureSoftAp(Context context, String ssid, String password)
            throws Exception {
        Class<?> softApClass = Class.forName("android.net.wifi.SoftApConfiguration");
        Class<?> builderClass = Class.forName("android.net.wifi.SoftApConfiguration$Builder");
        Object builder = builderClass.getConstructor().newInstance();

        int securityType = softApClass.getField("SECURITY_TYPE_WPA2_PSK").getInt(null);
        int band = softApClass.getField("BAND_2GHZ").getInt(null);

        builderClass.getMethod("setSsid", String.class).invoke(builder, ssid);
        invokeSetPassphrase(builderClass, builder, password, securityType);
        builderClass.getMethod("setBand", int.class).invoke(builder, band);
        // OEM images may keep a client allowlist or idle auto-shutdown enabled by default,
        // which silently blocks the station or kills the AP during the long OTA wait. The
        // Shizuku path applies these too; ignore their absence on older releases.
        invokeBooleanSetter(builderClass, builder, "setClientControlByUserEnabled", false);
        invokeBooleanSetter(builderClass, builder, "setAutoShutdownEnabled", false);

        Object configuration = builderClass.getMethod("build").invoke(builder);

        WifiManager wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifiManager == null) {
            throw new IllegalStateException("WifiManager unavailable");
        }
        Method setConfigMethod = WifiManager.class.getMethod(
                "setSoftApConfiguration", softApClass);
        Object accepted = setConfigMethod.invoke(wifiManager, configuration);
        if (!(accepted instanceof Boolean) || !((Boolean) accepted)) {
            throw new IllegalStateException("WifiManager rejected the SoftAP configuration");
        }
    }

    private static void invokeBooleanSetter(Class<?> builderClass, Object builder,
            String name, boolean value) {
        try {
            builderClass.getMethod(name, boolean.class).invoke(builder, value);
        } catch (Exception ignored) {
            // Setter is optional on older releases.
        }
    }

    /**
     * setPassphrase changed shape across releases: {@code (String,int)} on API 30+,
     * {@code (String,int,int)} on some vendor builds, {@code (String,int,boolean)} on newer
     * AOSP builds. Try them in that order.
     */
    private static void invokeSetPassphrase(Class<?> builderClass, Object builder,
            String password, int securityType) throws Exception {
        try {
            builderClass.getMethod("setPassphrase", String.class, int.class)
                    .invoke(builder, password, securityType);
            return;
        } catch (NoSuchMethodException ignored) {
        }
        try {
            builderClass.getMethod("setPassphrase", String.class, int.class, int.class)
                    .invoke(builder, password, securityType, 0);
            return;
        } catch (NoSuchMethodException ignored) {
        }
        builderClass.getMethod("setPassphrase", String.class, int.class, boolean.class)
                .invoke(builder, password, securityType, false);
    }

    // ------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------

    private static Context systemContext() throws Exception {
        Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
        Object activityThread = activityThreadClass.getMethod("systemMain").invoke(null);
        return (Context) activityThreadClass.getMethod("getSystemContext").invoke(activityThread);
    }

    private static void setApBand2Ghz(WifiConfiguration config) {
        try {
            Field field = WifiConfiguration.class.getField("apBand");
            field.setInt(config, 0);
            return;
        } catch (Exception ignored) {
        }
        try {
            Field field = WifiConfiguration.class.getDeclaredField("apBand");
            field.setAccessible(true);
            field.setInt(config, 0);
        } catch (Exception ignored) {
            // Older builds default to 2.4 GHz; leave the default in place.
        }
    }

    private static String quoteWifiString(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static int intArg(Object[] args) {
        if (args != null && args.length > 0 && args[0] instanceof Number) {
            return ((Number) args[0]).intValue();
        }
        return -1;
    }

    private static List<String> asList(String[] values) {
        if (values == null || values.length == 0) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>(values.length);
        for (String value : values) {
            if (value != null) {
                list.add(value);
            }
        }
        return list;
    }

    private static void report(Throwable error) {
        Throwable cause = error;
        while (cause instanceof InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        System.err.println("HOTSPOT_ERROR: " + cause.getClass().getName() + ": "
                + cause.getMessage());
        System.err.flush();
    }
}
