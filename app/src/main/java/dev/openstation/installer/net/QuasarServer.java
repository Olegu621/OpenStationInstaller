package dev.openstation.installer.net;

import android.content.Context;

import dev.openstation.installer.ota.OtaRepository;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.KeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal fake Quasar server for the station install pipeline.
 *
 * <p>Binds a TLS listener (station's {@code quasar.yandex.net} traffic that the DNS/hotspot
 * layer redirects here) and a plain-HTTP listener (connectivity probes and firmware that
 * checks updates over HTTP). Serves the OTA update descriptor, the ADB-enabling
 * {@code get_sync_info} config, and the OTA ZIP itself from {@link OtaRepository}.</p>
 *
 * <p>Paths outside the install-specific endpoints are mostly answered locally
 * (telemetry locally, unknown quasar paths via a short TLS proxy to the real backend with a
 * local JSON fallback); S3/updater paths are refused.</p>
 */
public final class QuasarServer implements AutoCloseable {

    private static final String UPSTREAM_HOST = "quasar.yandex.net";

    private static final String HOST_QUASAR_NET = "quasar.yandex.net";
    private static final String HOST_QUASAR_RU = "quasar.yandex.ru";
    private static final String HOST_SCBH = "scbh.yandex.net";
    private static final String HOST_UPDATER = "updater.mobile.yandex.net";
    private static final String HOST_S3 = "quasar.s3.yandex.net";
    private static final String HOST_CDN_OTA = "cdnragrcyui4owdlxwfs.svc.cdn.yandex.net";
    private static final String HOST_OAUTH = "oauth.yandex.ru";
    private static final String HOST_LOGIN = "login.yandex.ru";
    private static final String HOST_MOBILEPROXY = "mobileproxy.passport.yandex.net";

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_HEADER_LINE_BYTES = 8 * 1024;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final long MAX_DRAIN_BYTES = 1024L * 1024;
    private static final int WORKER_THREADS = 16;

    private static final String FORBIDDEN_JSON = "{\"error\":\"forbidden\"}";
    private static final String NO_UPDATE_JSON = "{\"hasUpdate\":false}";
    private static final String NO_UPDATES_V4_JSON = "{\"updates\":[]}";
    private static final String NO_ALLOW_JSON = "{\"allow\":false}";
    /** The kit answers every {@code /register} with this, regardless of the real backend. */
    private static final String REGISTER_OK_JSON = "{\"message\":\"allvalid\",\"status\":\"ok\"}";
    /** Local fallback for a backend path the installer does not fake. */
    private static final String OK_JSON = "{\"status\":\"ok\"}";

    /** Synthetic account the SUW "activates"; only a stable uid/login pair is needed. */
    private static final String FAKE_UID = "1000000001";
    private static final String FAKE_LOGIN = "openstation";
    /** Shape of oauth.yandex.ru/token's success response, as parsed by the station's authd. */
    private static final String TOKEN_JSON =
            "{\"access_token\":\"openstation-local\",\"expires_in\":31536000,"
            + "\"token_type\":\"bearer\","
            + "\"scope\":\"login:info login:email login:avatar\","
            + "\"refresh_token\":\"openstation-local-refresh\"}";
    /** Shape of login.yandex.ru/info?format=json. */
    private static final String USERINFO_JSON =
            "{\"id\":\"" + FAKE_UID + "\",\"login\":\"" + FAKE_LOGIN + "\","
            + "\"display_name\":\"OpenStation\",\"real_name\":\"OpenStation\","
            + "\"first_name\":\"OpenStation\",\"last_name\":\"\",\"sex\":null,"
            + "\"default_email\":\"openstation@yandex.ru\","
            + "\"emails\":[\"openstation@yandex.ru\"],\"birthday\":\"\","
            + "\"default_avatar_id\":\"0-0\",\"is_avatar_empty\":true,"
            + "\"public_id\":\"openstation\",\"psk_id\":\"openstation\"}";

    private static final long MAX_PROXY_BODY_BYTES = 64L * 1024;
    private static final int MAX_PROXY_RESPONSE_BYTES = 1024 * 1024;
    private static final int UPSTREAM_CONNECT_TIMEOUT_MS = 6000;
    private static final int UPSTREAM_READ_TIMEOUT_MS = 10000;

    /** Injected ADB activation config returned for every {@code get_sync_info} variant. */
    private static final String SYNC_INFO_JSON =
            "{\"status\":\"ok\",\"config\":{\"account_config\":{\"spotter\":\"alisa\"},"
            + "\"device_config\":{\"name\":\"quasar\",\"adbd\":{\"remoteActivation\":true,"
            + "\"network\":true,\"fullDurationMs\":31536000000}},"
            + "\"system_config\":{\"adbd\":{\"remoteActivation\":true,\"network\":true,"
            + "\"fullDurationMs\":31536000000},\"com.yandex.tv.services.platform\":"
            + "{\"adbEnabled\":true,\"developmentSettingsEnabled\":true,"
            + "\"androidSettingsConfig\":{\"enabled\":true,\"globalSettingsMap\":{"
            + "\"adb_enabled\":{\"value\":\"1\",\"valueType\":\"INT\"},"
            + "\"development_settings_enabled\":{\"value\":\"1\",\"valueType\":\"INT\"}}}},"
            + "\"com.yandex.launcher.updaterapp\":{\"settings\":{\"updatesV4Api\":false}}},"
            + "\"adbd\":{\"remoteActivation\":true,\"network\":true,"
            + "\"fullDurationMs\":31536000000},\"com.yandex.tv.services.platform\":"
            + "{\"adbEnabled\":true,\"developmentSettingsEnabled\":true,"
            + "\"androidSettingsConfig\":{\"enabled\":true,\"globalSettingsMap\":{"
            + "\"adb_enabled\":{\"value\":\"1\",\"valueType\":\"INT\"},"
            + "\"development_settings_enabled\":{\"value\":\"1\",\"valueType\":\"INT\"}}}},"
            + "\"com.yandex.launcher.updaterapp\":{\"settings\":{\"updatesV4Api\":false}}},"
            + "\"subscription\":{\"mode\":\"subscription\",\"enabled\":true,"
            + "\"ttl\":31536000,\"status\":\"active\",\"auto_renew\":false}}";

    /** Receives one line per distinct request (method, path, status); may be called on any thread. */
    public interface Listener {
        void onRequest(String line);
    }

    private final Context context;
    private final int httpsPort;
    private final int httpPort;
    private final OtaRepository ota;
    private final QuasarEndpoints endpoints;
    private final Listener listener;
    /** Deduplicates the journal echo so an OTA download does not flood it. */
    private final Set<String> notifiedRequests = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean certRejectionReported = new AtomicBoolean();

    private final ExecutorService workers = Executors.newFixedThreadPool(
            WORKER_THREADS, new WorkerThreadFactory());
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile ServerSocket httpsServer;
    private volatile ServerSocket httpServer;

    public QuasarServer(Context context, int httpsPort, int httpPort,
                        OtaRepository ota, QuasarEndpoints endpoints) {
        this(context, httpsPort, httpPort, ota, endpoints, null);
    }

    public QuasarServer(Context context, int httpsPort, int httpPort,
                        OtaRepository ota, QuasarEndpoints endpoints, Listener listener) {
        this.context = context;
        this.httpsPort = httpsPort;
        this.httpPort = httpPort;
        this.ota = ota;
        this.endpoints = endpoints != null ? endpoints : new QuasarEndpoints();
        this.listener = listener;
    }

    /** Loads the bundled TLS material and binds both listeners. Fails fast on bad certs. */
    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("QuasarServer is closed");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        SSLServerSocket secure = null;
        ServerSocket plain = null;
        try {
            SSLContext sslContext = buildSslContext();
            secure = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket();
            secure.setReuseAddress(true);
            secure.setNeedClientAuth(false);
            secure.bind(new InetSocketAddress("0.0.0.0", httpsPort), 64);
            plain = new ServerSocket();
            plain.setReuseAddress(true);
            plain.bind(new InetSocketAddress("0.0.0.0", httpPort), 64);
            this.httpsServer = secure;
            this.httpServer = plain;
        } catch (Exception e) {
            closeQuietly(secure);
            closeQuietly(plain);
            started.set(false);
            System.out.println("QUASAR start failed: " + e);
            throw new IllegalStateException("QuasarServer failed to start: " + e.getMessage(), e);
        }
        final ServerSocket tlsListener = secure;
        final ServerSocket plainListener = plain;
        startAcceptThread("quasar-accept-tls", () -> acceptLoop(tlsListener, true));
        startAcceptThread("quasar-accept-http", () -> acceptLoop(plainListener, false));
        System.out.println("QUASAR listening https=0.0.0.0:" + httpsPort
                + " http=0.0.0.0:" + httpPort);
    }

    /** Closes both listeners and every open connection. Safe to call more than once. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeQuietly(httpsServer);
        closeQuietly(httpServer);
        httpsServer = null;
        httpServer = null;
        for (Socket socket : clients) {
            closeQuietly(socket);
        }
        clients.clear();
        workers.shutdownNow();
        System.out.println("QUASAR stopped");
    }

    /** Clears the per-request dedupe set so local self-tests do not hide later station hits. */
    public void resetNotifications() {
        notifiedRequests.clear();
    }

    // ------------------------------------------------------------------ listeners

    private void startAcceptThread(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
    }

    private void acceptLoop(ServerSocket listener, boolean tls) {
        String scheme = tls ? "TLS" : "HTTP";
        while (!closed.get()) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                if (!closed.get()) {
                    System.out.println("QUASAR " + scheme + " accept failed: " + e);
                }
                return;
            }
            clients.add(socket);
            try {
                workers.execute(() -> handleConnection(socket, tls));
            } catch (RejectedExecutionException e) {
                clients.remove(socket);
                closeQuietly(socket);
            }
        }
    }

    // ------------------------------------------------------------------ connections

    private void handleConnection(Socket socket, boolean tls) {
        String method = null;
        String logPath = "-";
        int status = 0;
        long bytes = 0;
        try {
            socket.setSoTimeout(READ_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            Request request = readRequest(in);
            if (request == null) {
                return;
            }
            method = request.method;
            logPath = safeLogPath(request.path);
            Reply reply = tls ? serveSecure(request, in, out, false) : servePlain(request, in, out);
            status = reply.status;
            bytes = reply.bytes;
            out.flush();
        } catch (SocketTimeoutException e) {
            status = status == 0 ? 408 : status;
        } catch (IOException e) {
            status = status == 0 ? 500 : status;
            if (!closed.get()) {
                if (isTlsCertRejection(e)) {
                    reportCertRejectionOnce();
                } else if (!isNormalDisconnect(e)) {
                    System.out.println("QUASAR connection error: " + e);
                }
            }
        } catch (Exception e) {
            status = status == 0 ? 500 : status;
            if (!closed.get()) {
                System.out.println("QUASAR connection error: " + e);
            }
        } finally {
            if (method != null) {
                int code = status == 0 ? 500 : status;
                System.out.println("QUASAR " + method + " " + logPath
                        + " -> " + code + " " + bytes);
                Listener sink = listener;
                if (sink != null) {
                    String key = method + " " + logPath + " " + code;
                    if (notifiedRequests.size() < 500 && notifiedRequests.add(key)) {
                        try {
                            sink.onRequest(method + " " + logPath + " -> " + code);
                        } catch (RuntimeException ignored) {
                            // A journal sink must never break the server.
                        }
                    }
                }
            }
            clients.remove(socket);
            closeQuietly(socket);
        }
    }

    private static boolean isNormalDisconnect(IOException e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("connection reset") || lower.contains("broken pipe")
                || lower.contains("socket closed") || lower.contains("closed by peer");
    }

    /**
     * TLS alert 46/48 from the station: it does not trust the eMudhra -> AAA chain.
     * Documented causes: builds newer than 0921 (seen on 5000000939) revoke the CA,
     * and a factory reset can itself change the trust store. The alert alone cannot
     * tell which, so neither the journal nor the thrown error may assert a build or
     * order a destructive reset; the guidance names both cases.
     */
    private static boolean isTlsCertRejection(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("unknown_ca") || lower.contains("unknown ca")
                    || lower.contains("certificate_unknown") || lower.contains("certificate unknown")
                    || lower.contains("bad_certificate") || lower.contains("bad certificate")
                    || lower.contains("certificate_expired") || lower.contains("expired")
                    || lower.contains("not yet valid") || lower.contains("notyetvalid")) {
                return true;
            }
        }
        return false;
    }

    /** Exposed for the on-device self-test; production code uses the private helper. */
    public static boolean isCertificateRejection(Throwable error) {
        return isTlsCertRejection(error);
    }

    /**
     * Actionable text for a station that refused the kit CA. Lower-case first letter:
     * callers prefix it with the event source ("QUASAR TLS: ", "TLS: ", "Станция: ").
     * The alert does not identify the station's build, so this must not claim one.
     */
    public static String certificateRejectionAdvice() {
        return "станция отклонила TLS-сертификат (unknown_ca) — не доверяет цепочке"
                + " eMudhra→AAA. На прошивке новее 0921 (например, 5000000939) это"
                + " ожидаемо: нужен заводской откат на 0896 (кнопка микрофонов при подаче"
                + " питания, 5–10 с до жёлтого кольца) или USB-флешер. Если сборка станции"
                + " 0921/1.56, сброс не обязателен: проверьте сборку и повторите запуск.";
    }

    /** True once the station has refused the kit certificate with a TLS alert. */
    public boolean certificateRejected() {
        return certRejectionReported.get();
    }

    private void reportCertRejectionOnce() {
        if (!certRejectionReported.compareAndSet(false, true)) {
            return;
        }
        String advice = certificateRejectionAdvice();
        System.out.println("QUASAR TLS: " + advice);
        Listener sink = listener;
        if (sink == null) {
            return;
        }
        try {
            sink.onRequest("TLS: " + advice);
        } catch (RuntimeException ignored) {
            // A journal sink must never break the server.
        }
    }

    // ------------------------------------------------------------------ HTTPS

    private Reply serveSecure(Request request, InputStream in, OutputStream out,
                              boolean allowLocalPlainHost)
            throws IOException {
        String host = hostOf(request);
        String lowerPath = request.path.toLowerCase(Locale.ROOT);
        String localIp = endpoints.localIp;
        boolean localPlainHost = allowLocalPlainHost
                && ("127.0.0.1".equals(host) || "localhost".equals(host)
                    || (localIp != null && !localIp.isEmpty() && localIp.equals(host)));

        if (HOST_UPDATER.equals(host)) {
            drainBody(request, in);
            if (isUpdateCheckPath(lowerPath)) {
                return sendJsonNoStore(out, request, 200, NO_UPDATE_JSON);
            }
            return sendJson(out, request, 403, FORBIDDEN_JSON);
        }
        if (isPassportHost(host)) {
            return servePassport(host, request, in, out);
        }
        if (HOST_S3.equals(host) || HOST_CDN_OTA.equals(host)
                || host.endsWith(".svc.cdn.yandex.net")
                || (!isQuasarHost(host) && !localPlainHost)) {
            drainBody(request, in);
            return sendJson(out, request, 403, FORBIDDEN_JSON);
        }

        if ("/generate_204".equals(lowerPath)) {
            drainBody(request, in);
            return sendNoContentWithStartTime(out);
        }
        if (lowerPath.contains("check_updates")) {
            drainBody(request, in);
            boolean suppressed = suppressUpdate(request);
            // Version/platform only: never the device id or any token. This tells the
            // next hardware run whether the station already reports 0921 and whether the
            // offer was suppressed, which the plain "-> 200" line cannot show.
            Listener sink = listener;
            if (sink != null) {
                try {
                    String version = queryParam(request, "version");
                    String platform = queryParam(request, "platform");
                    String note = "check_updates version="
                            + (version == null || version.isEmpty() ? "?" : version)
                            + " platform="
                            + (platform == null || platform.isEmpty() ? "?" : platform)
                            + " -> " + (suppressed || !endpoints.offerOta
                            ? "no-update" : "offer");
                    if (notifiedRequests.size() < 500 && notifiedRequests.add(note)) {
                        sink.onRequest(note);
                    }
                } catch (RuntimeException ignored) {
                    // A journal sink must never break the server.
                }
            }
            if (suppressed) {
                return sendJsonNoStore(out, request, 200, NO_UPDATE_JSON);
            }
            if (!endpoints.offerOta) {
                return sendJsonNoStore(out, request, 200, NO_UPDATE_JSON);
            }
            return sendJson(out, request, 200, otaJson());
        }
        if (lowerPath.contains("allow_update")) {
            drainBody(request, in);
            if (suppressUpdate(request)) {
                return sendJsonNoStore(out, request, 200, NO_UPDATE_JSON);
            }
            if (!endpoints.offerOta) {
                return sendJsonNoStore(out, request, 200, NO_ALLOW_JSON);
            }
            return sendJson(out, request, 200, otaJson());
        }
        if (lowerPath.contains("confirm_update")) {
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200, "false");
        }
        String cleanLowerPath = lowerPath;
        int qIdx = cleanLowerPath.indexOf('?');
        if (qIdx >= 0) {
            cleanLowerPath = cleanLowerPath.substring(0, qIdx);
        }
        while (cleanLowerPath.endsWith("/") && cleanLowerPath.length() > 1) {
            cleanLowerPath = cleanLowerPath.substring(0, cleanLowerPath.length() - 1);
        }
        if (cleanLowerPath.startsWith("/tv/api/v4/") && cleanLowerPath.endsWith("/updates")) {
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200, NO_UPDATES_V4_JSON);
        }
        if (lowerPath.contains("get_sync_info")) {
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200, SYNC_INFO_JSON);
        }
        if (otaReady() && isOtaPath(lowerPath)) {
            drainBody(request, in);
            return serveOta(request, out);
        }
        if (lowerPath.contains("register")) {
            // The kit proxies /register to the real backend but ALWAYS answers the station
            // with allvalid: a 403 or a canned "OK" makes the station report
            // SOMETHING_WENT_WRONG right after NETWORK_CONNECT_OK (2026-12-14 15:05 run).
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200, REGISTER_OK_JSON);
        }
        return proxyOrFallback(out, request, in);
    }

    /**
     * Passport lane. The station's activation redeems the BLE x-token code at
     * {@code oauth.yandex.ru} and then reads the account from {@code login.yandex.ru};
     * the kit's multi-SAN certificate covers both (plus mobileproxy), so the traffic can
     * be answered locally. Auth requests never leave the phone: no real token is involved
     * and nothing is forwarded upstream.
     */
    private Reply servePassport(String host, Request request, InputStream in, OutputStream out)
            throws IOException {
        String lowerPath = request.path.toLowerCase(Locale.ROOT);
        byte[] body = readBodyLimited(request, in);
        notifyPassport(host, request, body);
        if (HOST_OAUTH.equals(host) && lowerPath.contains("token")) {
            return sendJsonNoStore(out, request, 200, TOKEN_JSON);
        }
        if (HOST_LOGIN.equals(host)) {
            return sendJsonNoStore(out, request, 200, USERINFO_JSON);
        }
        return sendJsonNoStore(out, request, 200, OK_JSON);
    }

    /**
     * Journals one auth request: host, method, path and the non-secret form fields only.
     * The x-token code itself is never logged — only whether it was present and its length —
     * so the exported log stays free of credentials.
     */
    private void notifyPassport(String host, Request request, byte[] body) {
        Listener sink = listener;
        if (sink == null) {
            return;
        }
        try {
            StringBuilder note = new StringBuilder("passport ");
            note.append(host).append(' ').append(request.method).append(' ')
                    .append(safeLogPath(request.path));
            String form = new String(body, StandardCharsets.UTF_8);
            String grant = formField(form, "grant_type");
            if (grant != null) {
                note.append(" grant_type=").append(sanitizeField(grant));
            }
            String code = formField(form, "code");
            if (code != null) {
                note.append(" code_len=").append(code.length());
            }
            String client = formField(form, "client_id");
            if (client != null) {
                note.append(" client_id=").append(sanitizeField(client));
            }
            if (body.length > 0 && code == null && grant == null) {
                note.append(" body_len=").append(body.length);
            }
            if (notifiedRequests.size() < 500 && notifiedRequests.add(note.toString())) {
                sink.onRequest(note.toString());
            }
        } catch (RuntimeException ignored) {
            // A journal sink must never break the server.
        }
    }

    /** Reads one URL-encoded form field; {@code null} when absent. */
    private static String formField(String form, String name) {
        if (form == null || form.isEmpty()) {
            return null;
        }
        for (String pair : form.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals >= 0 ? pair.substring(0, equals) : pair;
            if (!name.equals(urlDecode(key))) {
                continue;
            }
            return equals >= 0 ? urlDecode(pair.substring(equals + 1)) : "";
        }
        return null;
    }

    /** Keeps a form value safe for the journal: short, printable, no separators. */
    private static String sanitizeField(String value) {
        StringBuilder clean = new StringBuilder(Math.min(value.length(), 64));
        for (int i = 0; i < value.length() && clean.length() < 64; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            clean.append(ok ? c : '?');
        }
        return clean.toString();
    }

    /**
     * Reads the request body up to a small cap. A short read is returned as-is: the journal
     * note only needs the form fields, and the reply is sent either way.
     */
    private static byte[] readBodyLimited(Request request, InputStream in) {
        long length = Math.min(request.contentLength(), MAX_PROXY_BODY_BYTES);
        if (length <= 0) {
            return new byte[0];
        }
        byte[] body = new byte[(int) length];
        int off = 0;
        try {
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        } catch (IOException ignored) {
            // Fall through with whatever arrived.
        }
        if (off == body.length) {
            return body;
        }
        byte[] trimmed = new byte[off];
        System.arraycopy(body, 0, trimmed, 0, off);
        return trimmed;
    }

    private boolean isOtaPath(String lowerPath) {
        String platform = endpoints.platform;
        if (platform == null || platform.isEmpty()) {
            platform = "yandexstation_2";
        }
        platform = platform.toLowerCase(Locale.ROOT);
        return lowerPath.startsWith("/" + platform + "/ota/") && lowerPath.endsWith(".zip");
    }

    private boolean otaReady() {
        return ota != null && ota.isReady();
    }

    private static boolean isUpdateCheckPath(String lowerPath) {
        return lowerPath.contains("check_updates") || lowerPath.contains("allow_update")
                || lowerPath.contains("updates");
    }

    private static boolean isQuasarHost(String host) {
        return HOST_QUASAR_NET.equals(host) || HOST_QUASAR_RU.equals(host)
                || HOST_SCBH.equals(host);
    }

    private static boolean isPassportHost(String host) {
        return HOST_OAUTH.equals(host) || HOST_LOGIN.equals(host)
                || HOST_MOBILEPROXY.equals(host);
    }

    /** Normalized {@code Host}: lowercase, no port, no trailing dot. Empty when absent. */
    private static String hostOf(Request request) {
        String host = request.header("Host");
        if (host == null) {
            return "";
        }
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            return "";
        }
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close >= 0) {
                host = host.substring(0, close + 1);
            }
        } else {
            int colon = host.indexOf(':');
            if (colon >= 0) {
                host = host.substring(0, colon);
            }
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    /**
     * True when the update must not be offered: a station reporting another platform, or
     * one already running our version. Mirrors the kit's platform check and
     * {@code cur.startswith(ver) || ver.startswith(cur) || ver in cur.split(".")}.
     */
    private boolean suppressUpdate(Request request) {
        String platform = queryParam(request, "platform");
        if (platform == null || platform.isEmpty()) {
            platform = queryParam(request, "device_type");
        }
        String carriedPlatform = endpoints.platform != null ? endpoints.platform : "";
        if (platform != null && !platform.isEmpty()
                && !platform.equals(carriedPlatform)) {
            return true;
        }
        String version = queryParam(request, "version");
        if (version == null || version.isEmpty()) {
            return false;
        }
        String carriedVersion = endpoints.otaVersion != null
                ? endpoints.otaVersion : "5000000921";
        return versionsMatch(version, carriedVersion);
    }

    private static boolean versionsMatch(String reported, String carried) {
        if (reported.startsWith(carried) || carried.startsWith(reported)
                || carried.equals(reported)) {
            return true;
        }
        if ("5000000921".equals(carried)
                && (reported.startsWith("3.367.25") || "3.367.25".startsWith(reported))) {
            return true;
        }
        for (String component : reported.split("\\.")) {
            if (carried.equals(component)) {
                return true;
            }
        }
        return false;
    }

    private static String queryParam(Request request, String name) {
        String query = request.query;
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String key = equals >= 0 ? pair.substring(0, equals) : pair;
            if (!name.equals(urlDecode(key))) {
                continue;
            }
            return equals >= 0 ? urlDecode(pair.substring(equals + 1)) : "";
        }
        return null;
    }

    private static String urlDecode(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    // ------------------------------------------------------------------ plain HTTP

    /**
     * Plain-HTTP listener. The station falls back to {@code http://<fallbackIp>/…} for
     * the update download; the kit server answers both schemes from the same routes.
     * Redirecting that fallback to HTTPS made the station report status 1 after a
     * successful join (2026-12-14 hardware log), so serve the same handlers here.
     */
    private Reply servePlain(Request request, InputStream in, OutputStream out)
            throws IOException {
        return serveSecure(request, in, out, true);
    }

    // ------------------------------------------------------------------ backend passthrough

    /**
     * Last resort for a quasar-host path the installer does not fake. The kit proxies these
     * to the real backend; returning 403 (or a canned "OK") there makes the station report
     * {@code SOMETHING_WENT_WRONG} after it joins. A small request is replayed over TLS to
     * the real host; telemetry is answered locally; any failure falls back to a minimal
     * {@code {"status":"ok"}} so the station still receives valid JSON.
     */
    private Reply proxyOrFallback(OutputStream out, Request request, InputStream in)
            throws IOException {
        String host = hostOf(request);
        String lowerPath = request.path == null
                ? "" : request.path.toLowerCase(Locale.ROOT);
        if (lowerPath.startsWith("/glagol/") || lowerPath.startsWith("/telemetry")
                || lowerPath.startsWith("/metrics")) {
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200, OK_JSON);
        }
        String cleanLowerPath = stripQueryAndSlash(lowerPath);
        boolean tvSettings = isTvSettingsPath(cleanLowerPath);
        boolean smallBody = request.header("Transfer-Encoding") == null
                && request.contentLength() <= MAX_PROXY_BODY_BYTES;
        if (!smallBody) {
            drainBody(request, in);
            return sendJsonNoStore(out, request, 200,
                    tvSettings ? rewriteTvSettingsJson(null) : OK_JSON);
        }
        byte[] body = new byte[0];
        long length = request.contentLength();
        if (length > 0) {
            body = new byte[(int) length];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) {
                    return sendJsonNoStore(out, request, 200,
                            tvSettings ? rewriteTvSettingsJson(null) : OK_JSON);
                }
                off += n;
            }
        }
        if (isQuasarHost(host)) {
            try {
                Reply reply = proxyUpstream(host, request, body, out, tvSettings);
                if (reply != null) {
                    return reply;
                }
            } catch (Exception e) {
                System.out.println("QUASAR proxy " + safeLogPath(request.path)
                        + " failed: " + e);
            }
        }
        return sendJsonNoStore(out, request, 200,
                tvSettings ? rewriteTvSettingsJson(null) : OK_JSON);
    }

    private static String stripQueryAndSlash(String lowerPath) {
        if (lowerPath == null) {
            return "";
        }
        String clean = lowerPath;
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        while (clean.endsWith("/") && clean.length() > 1) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return clean;
    }

    static boolean isTvSettingsPath(String cleanLowerPath) {
        return cleanLowerPath != null
                && cleanLowerPath.startsWith("/tv/api/v4/")
                && cleanLowerPath.endsWith("/settings");
    }

    /**
     * Rewrites {@code /tv/api/v4/.../settings} responses so the TV platform services keep ADB
     * enabled and updaterapp stays on legacy {@code /check_updates} rather than enabling
     * {@code updatesV4Api} / disabling ADB mid-exploit.
     */
    public static String rewriteTvSettingsJson(String rawJson) {
        JSONObject root = null;
        if (rawJson != null && !rawJson.trim().isEmpty()) {
            try {
                root = new JSONObject(rawJson);
            } catch (Exception ignored) {
                // Non-object / empty upstream payload falls back to a clean overlay JSON.
            }
        }
        if (root == null) {
            root = new JSONObject();
            try {
                root.put("status", "ok");
            } catch (Exception ignored) {
            }
        }
        rewriteSettingsTree(root);
        injectTvSettingsOverlay(root);
        JSONObject settingsObj = root.optJSONObject("settings");
        if (settingsObj != null) {
            injectTvSettingsOverlay(settingsObj);
        }
        JSONObject dataObj = root.optJSONObject("data");
        if (dataObj != null) {
            injectTvSettingsOverlay(dataObj);
        }
        JSONObject configObj = root.optJSONObject("config");
        if (configObj != null) {
            injectTvSettingsOverlay(configObj);
            JSONObject sysCfg = configObj.optJSONObject("system_config");
            if (sysCfg != null) {
                injectTvSettingsOverlay(sysCfg);
            }
        }
        return root.toString();
    }

    private static void rewriteSettingsTree(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String key = names.optString(i, "");
                    Object val = obj.opt(key);
                    rewriteSettingsTree(val);
                    try {
                        if ("updatesV4Api".equals(key)) {
                            obj.put(key, false);
                        } else if ("adbEnabled".equals(key) || "developmentSettingsEnabled".equals(key)) {
                            obj.put(key, true);
                        } else if ("adb_enabled".equals(key) || "development_settings_enabled".equals(key)) {
                            if (val instanceof JSONObject) {
                                JSONObject entry = (JSONObject) val;
                                entry.put("value", "1");
                                if (!entry.has("valueType")) {
                                    entry.put("valueType", "INT");
                                }
                            } else if (val instanceof Boolean) {
                                obj.put(key, true);
                            } else if (val instanceof Number) {
                                obj.put(key, 1);
                            } else {
                                obj.put(key, "1");
                            }
                        } else if ("com.yandex.tv.services.platform".equals(key) && val instanceof JSONObject) {
                            injectTvPlatformEntry((JSONObject) val);
                        } else if ("com.yandex.launcher.updaterapp".equals(key) && val instanceof JSONObject) {
                            injectUpdaterOffEntry((JSONObject) val);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                rewriteSettingsTree(arr.opt(i));
            }
        }
    }

    private static void injectTvSettingsOverlay(JSONObject target) {
        try {
            target.put("adbEnabled", true);
            target.put("developmentSettingsEnabled", true);
            target.put("updatesV4Api", false);

            JSONObject platform = target.optJSONObject("com.yandex.tv.services.platform");
            if (platform == null) {
                platform = new JSONObject();
                target.put("com.yandex.tv.services.platform", platform);
            }
            injectTvPlatformEntry(platform);

            JSONObject updater = target.optJSONObject("com.yandex.launcher.updaterapp");
            if (updater == null) {
                updater = new JSONObject();
                target.put("com.yandex.launcher.updaterapp", updater);
            }
            injectUpdaterOffEntry(updater);
        } catch (Exception ignored) {
        }
    }

    private static void injectTvPlatformEntry(JSONObject platform) throws Exception {
        platform.put("adbEnabled", true);
        platform.put("developmentSettingsEnabled", true);
        JSONObject asc = platform.optJSONObject("androidSettingsConfig");
        if (asc == null) {
            asc = new JSONObject();
            platform.put("androidSettingsConfig", asc);
        }
        asc.put("enabled", true);
        JSONObject gmap = asc.optJSONObject("globalSettingsMap");
        if (gmap == null) {
            gmap = new JSONObject();
            asc.put("globalSettingsMap", gmap);
        }
        gmap.put("adb_enabled", new JSONObject().put("value", "1").put("valueType", "INT"));
        gmap.put("development_settings_enabled", new JSONObject().put("value", "1").put("valueType", "INT"));
    }

    private static void injectUpdaterOffEntry(JSONObject updater) throws Exception {
        JSONObject settings = updater.optJSONObject("settings");
        if (settings == null) {
            settings = new JSONObject();
            updater.put("settings", settings);
        }
        settings.put("updatesV4Api", false);
    }

    /**
     * Replays one request over TLS to the real backend and buffers its reply. Returns
     * {@code null} when the exchange is unusable (bad status line, oversized body, no
     * response), so the caller can answer locally before any byte reaches the station.
     */
    private Reply proxyUpstream(String host, Request request, byte[] body, OutputStream out,
                                boolean tvSettings)
            throws IOException {
        SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
        try {
            socket.connect(new InetSocketAddress(host, 443), UPSTREAM_CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(UPSTREAM_READ_TIMEOUT_MS);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
            socket.startHandshake();

            StringBuilder head = new StringBuilder(256);
            head.append(request.method).append(' ').append(request.originForm)
                    .append(" HTTP/1.1\r\n");
            for (Header header : request.headers) {
                String name = header.name.toLowerCase(Locale.ROOT);
                if ("host".equals(name) || "connection".equals(name)
                        || "content-length".equals(name)
                        || "transfer-encoding".equals(name)
                        || "authorization".equals(name) || "cookie".equals(name)
                        || (tvSettings && "accept-encoding".equals(name))) {
                    continue;
                }
                head.append(header.name).append(": ").append(header.value).append("\r\n");
            }
            head.append("Host: ").append(host).append("\r\n");
            head.append("Content-Length: ").append(body.length).append("\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream upstream = socket.getOutputStream();
            upstream.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            upstream.write(body);
            upstream.flush();

            InputStream upstreamIn = socket.getInputStream();
            int[] budget = {MAX_HEADER_BYTES};
            String statusLine = readLine(upstreamIn, budget);
            if (statusLine == null) {
                return null;
            }
            String[] parts = statusLine.trim().split("\\s+");
            if (parts.length < 2) {
                return null;
            }
            int status;
            try {
                status = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return null;
            }
            String contentType = null;
            String contentEncoding = null;
            boolean chunked = false;
            long contentLength = -1;
            String line;
            while ((line = readLine(upstreamIn, budget)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (name.equalsIgnoreCase("Content-Type")) {
                    contentType = value;
                } else if (name.equalsIgnoreCase("Content-Encoding")) {
                    contentEncoding = value;
                } else if (name.equalsIgnoreCase("Transfer-Encoding")
                        && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                    chunked = true;
                } else if (name.equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                        // A malformed length falls through to chunked/EOF detection.
                    }
                }
            }
            byte[] responseBody;
            if (chunked) {
                responseBody = readChunked(upstreamIn, MAX_PROXY_RESPONSE_BYTES);
            } else if (contentLength >= 0) {
                if (contentLength > MAX_PROXY_RESPONSE_BYTES) {
                    return null;
                }
                responseBody = new byte[(int) contentLength];
                int off = 0;
                while (off < responseBody.length) {
                    int n = upstreamIn.read(responseBody, off, responseBody.length - off);
                    if (n < 0) {
                        return null;
                    }
                    off += n;
                }
            } else {
                responseBody = readToEof(upstreamIn, MAX_PROXY_RESPONSE_BYTES);
            }
            if (responseBody == null) {
                return null;
            }
            if (tvSettings) {
                if (status != 200) {
                    return null;
                }
                byte[] plainBody = responseBody;
                if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
                    plainBody = gunzipLimited(responseBody, MAX_PROXY_RESPONSE_BYTES);
                    if (plainBody == null) {
                        return null;
                    }
                }
                responseBody = rewriteTvSettingsJson(new String(plainBody, StandardCharsets.UTF_8))
                        .getBytes(StandardCharsets.UTF_8);
                contentType = "application/json; charset=utf-8";
                contentEncoding = null;
            }
            String replyHead = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                    + (contentType != null ? "Content-Type: " + contentType + "\r\n" : "")
                    + (contentEncoding != null ? "Content-Encoding: " + contentEncoding + "\r\n" : "")
                    + "Content-Length: " + responseBody.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(replyHead.getBytes(StandardCharsets.ISO_8859_1));
            long sent = 0;
            if (!request.isHead()) {
                out.write(responseBody);
                sent = responseBody.length;
            }
            out.flush();
            return new Reply(status, sent);
        } finally {
            closeQuietly(socket);
        }
    }

    /** Decodes a chunked upstream body; {@code null} when it exceeds {@code limit}. */
    private static byte[] readChunked(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int[] budget = {MAX_HEADER_BYTES};
        while (true) {
            String sizeLine = readLine(in, budget);
            if (sizeLine == null) {
                return null;
            }
            int semicolon = sizeLine.indexOf(';');
            if (semicolon >= 0) {
                sizeLine = sizeLine.substring(0, semicolon);
            }
            int size;
            try {
                size = Integer.parseInt(sizeLine.trim(), 16);
            } catch (NumberFormatException e) {
                return null;
            }
            if (size < 0 || (long) body.size() + size > limit) {
                return null;
            }
            if (size == 0) {
                String trailer;
                do {
                    trailer = readLine(in, budget);
                } while (trailer != null && !trailer.isEmpty());
                return body.toByteArray();
            }
            byte[] chunk = new byte[size];
            int off = 0;
            while (off < size) {
                int n = in.read(chunk, off, size - off);
                if (n < 0) {
                    return null;
                }
                off += n;
            }
            body.write(chunk);
            readLine(in, budget); // CRLF after the chunk data
        }
    }

    /** Reads to EOF, {@code null} when the body exceeds {@code limit}. */
    private static byte[] readToEof(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0) {
            if (body.size() + n > limit) {
                return null;
            }
            body.write(buffer, 0, n);
        }
        return body.toByteArray();
    }

    /** Inflates a gzipped upstream response up to {@code limit}; {@code null} on overflow/error. */
    private static byte[] gunzipLimited(byte[] gzipped, int limit) {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
            return readToEof(gz, limit);
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ OTA payload

    private Reply serveOta(Request request, OutputStream out) throws IOException {
        long total = Math.max(0, ota.length());
        long start = 0;
        long end = total - 1;
        boolean partial = false;
        boolean unsatisfiable = false;

        String range = request.header("Range");
        if (range != null) {
            long[] parsed = parseRange(range, total);
            if (parsed != null) {
                if (parsed.length == 1 && parsed[0] < 0) {
                    unsatisfiable = true;
                } else {
                    start = parsed[0];
                    end = parsed[1];
                    partial = true;
                }
            }
        }

        if (unsatisfiable) {
            String head = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                    + "Accept-Ranges: bytes\r\n"
                    + "Content-Range: bytes */" + total + "\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new Reply(416, 0);
        }

        long length = total > 0 ? end - start + 1 : 0;
        int status = partial ? 206 : 200;
        StringBuilder head = new StringBuilder(192);
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        head.append("Content-Type: application/zip\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        head.append("Content-Length: ").append(length).append("\r\n");
        if (partial) {
            head.append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        if (request.isHead() || length == 0) {
            return new Reply(status, 0);
        }

        long sent = 0;
        try (InputStream stream = ota.open(start)) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            while (sent < length) {
                int n = stream.read(buffer, 0, (int) Math.min(buffer.length, length - sent));
                if (n < 0) {
                    break;
                }
                out.write(buffer, 0, n);
                sent += n;
            }
            out.flush();
        } catch (IOException e) {
            System.out.println("QUASAR OTA stream failed after " + sent + "/" + length
                    + " bytes: " + e);
        }
        return new Reply(status, sent);
    }

    /**
     * Parses a single {@code bytes=...} range. Returns {@code null} to ignore the header
     * (multiple/unparsable ranges -> full response), {@code {-1}} when unsatisfiable,
     * otherwise {@code {start, end}} inclusive.
     */
    private static long[] parseRange(String header, long total) {
        String value = header.trim();
        if (!value.regionMatches(true, 0, "bytes=", 0, 6)) {
            return null;
        }
        String spec = value.substring(6).trim();
        if (spec.indexOf(',') >= 0) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String first = spec.substring(0, dash).trim();
        String second = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (first.isEmpty()) {
                long suffix = Long.parseLong(second);
                if (suffix < 0) {
                    return null;
                }
                if (suffix == 0 || total == 0) {
                    return new long[]{-1};
                }
                start = Math.max(0, total - suffix);
                end = total - 1;
            } else {
                start = Long.parseLong(first);
                end = second.isEmpty() ? total - 1 : Long.parseLong(second);
                if (start < 0) {
                    return null;
                }
                if (start >= total) {
                    return new long[]{-1};
                }
                if (end > total - 1) {
                    end = total - 1;
                }
                if (end < start) {
                    return null;
                }
            }
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ responses

    private static Reply sendJson(OutputStream out, Request request, int status, String json)
            throws IOException {
        return sendJson(out, request, status, json, false);
    }

    private static Reply sendJsonNoStore(OutputStream out, Request request, int status,
                                         String json) throws IOException {
        return sendJson(out, request, status, json, true);
    }

    private static Reply sendJson(OutputStream out, Request request, int status, String json,
                                  boolean noStore) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + (noStore ? "Cache-Control: no-store\r\n" : "")
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        long sent = 0;
        if (!request.isHead()) {
            out.write(body);
            sent = body.length;
        }
        out.flush();
        return new Reply(status, sent);
    }

    /** Clock hint used by the station's {@code /generate_204} probe (epoch microseconds). */
    private static Reply sendNoContentWithStartTime(OutputStream out) throws IOException {
        String head = "HTTP/1.1 204 No Content\r\n"
                + "Content-Length: 0\r\n"
                + "X-Start-Time: " + (System.currentTimeMillis() * 1000L) + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return new Reply(204, 0);
    }

    private static String reason(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 206:
                return "Partial Content";
            case 301:
                return "Moved Permanently";
            case 400:
                return "Bad Request";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 408:
                return "Request Timeout";
            case 413:
                return "Payload Too Large";
            case 416:
                return "Range Not Satisfiable";
            case 501:
                return "Not Implemented";
            case 502:
                return "Bad Gateway";
            case 500:
            default:
                return "Internal Server Error";
        }
    }

    // ------------------------------------------------------------------ OTA descriptor

    private String otaJson() {
        String platform = endpoints.platform != null ? endpoints.platform : "yandexstation_2";
        String version = endpoints.otaVersion != null ? endpoints.otaVersion : "5000000921";
        String localIp = endpoints.localIp != null ? endpoints.localIp : "";
        String url = "https://" + UPSTREAM_HOST + "/" + jsonEscape(platform)
                + "/ota/" + jsonEscape(version) + ".zip";
        long crc32 = endpoints.otaCrc32 & 0xFFFFFFFFL;
        return "{\"hasUpdate\":true,\"version\":\"" + jsonEscape(version) + "\","
                + "\"downloadUrl\":\"" + url + "\","
                + "\"crc32\":" + crc32 + ","
                + "\"critical\":true,"
                + "\"fallbackUrl\":\"" + url + "\","
                + "\"fallbackIp\":\"" + jsonEscape(localIp) + "\","
                + "\"updateId\":\"150484\"}";
    }

    private static String jsonEscape(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                escaped.append('\\').append(c);
            } else if (c < 0x20) {
                escaped.append(' ');
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    // ------------------------------------------------------------------ request parsing

    private static Request readRequest(InputStream in) throws IOException {
        int[] budget = {MAX_HEADER_BYTES};
        String requestLine = readLine(in, budget);
        if (requestLine == null) {
            return null;
        }
        while (requestLine.isEmpty()) {
            requestLine = readLine(in, budget);
            if (requestLine == null) {
                return null;
            }
        }
        String[] parts = requestLine.trim().split("\\s+");
        if (parts.length < 2) {
            throw new IOException("bad request line: " + requestLine);
        }
        String method = parts[0];
        String target = parts[1];
        String version = parts.length >= 3 ? parts[2] : "HTTP/1.0";

        List<Header> headers = new ArrayList<>();
        String line;
        while ((line = readLine(in, budget)) != null && !line.isEmpty()) {
            if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && !headers.isEmpty()) {
                Header last = headers.remove(headers.size() - 1);
                headers.add(new Header(last.name, last.value + " " + line.trim()));
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            headers.add(new Header(line.substring(0, colon).trim(),
                    line.substring(colon + 1).trim()));
        }
        return new Request(method, target, version, headers);
    }

    private static String readLine(InputStream in, int[] budget) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        boolean any = false;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (!any) {
                    return null;
                }
                break;
            }
            any = true;
            if (--budget[0] < 0) {
                throw new IOException("request headers exceed " + MAX_HEADER_BYTES + " bytes");
            }
            if (b == '\n') {
                break;
            }
            line.write(b);
            if (line.size() > MAX_HEADER_LINE_BYTES) {
                throw new IOException("header line too long");
            }
        }
        byte[] raw = line.toByteArray();
        int length = raw.length;
        if (length > 0 && raw[length - 1] == '\r') {
            length--;
        }
        return new String(raw, 0, length, StandardCharsets.ISO_8859_1);
    }

    private static void drainBody(Request request, InputStream in) {
        long remaining = Math.min(request.contentLength(), MAX_DRAIN_BYTES);
        if (remaining <= 0) {
            return;
        }
        try {
            byte[] buffer = new byte[8192];
            while (remaining > 0) {
                int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (n < 0) {
                    return;
                }
                remaining -= n;
            }
        } catch (IOException ignored) {
            // Best effort: the connection is closed right after the response anyway.
        }
    }

    private static String safeLogPath(String path) {
        if (path == null || path.isEmpty()) {
            return "-";
        }
        StringBuilder clean = new StringBuilder(Math.min(path.length(), 300));
        for (int i = 0; i < path.length() && clean.length() < 300; i++) {
            char c = path.charAt(i);
            clean.append(c < 0x20 || c == 0x7F ? '?' : c);
        }
        return clean.toString();
    }

    private static final class Request {
        final String method;
        final String target;
        final String version;
        final List<Header> headers;
        String path;
        String query;
        String originForm;

        Request(String method, String target, String version, List<Header> headers) {
            this.method = method;
            this.target = target;
            this.version = version;
            this.headers = headers;
            parseTarget();
        }

        boolean isHead() {
            return "HEAD".equalsIgnoreCase(method);
        }

        String header(String name) {
            for (Header header : headers) {
                if (header.name.equalsIgnoreCase(name)) {
                    return header.value;
                }
            }
            return null;
        }

        long contentLength() {
            String value = header("Content-Length");
            if (value == null) {
                return 0;
            }
            try {
                return Math.max(0, Long.parseLong(value.trim()));
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        private void parseTarget() {
            String value = target;
            if (value == null || value.isEmpty()) {
                value = "/";
            }
            if (value.startsWith("http://") || value.startsWith("https://")) {
                int scheme = value.indexOf("://") + 3;
                int slash = value.indexOf('/', scheme);
                value = slash < 0 ? "/" : value.substring(slash);
            }
            int question = value.indexOf('?');
            if (question >= 0) {
                path = value.substring(0, question);
                query = value.substring(question + 1);
            } else {
                path = value;
                query = null;
            }
            if (path.isEmpty()) {
                path = "/";
            }
            originForm = query != null ? path + "?" + query : path;
        }
    }

    private static final class Header {
        final String name;
        final String value;

        Header(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }

    private static final class Reply {
        final int status;
        final long bytes;

        Reply(int status, long bytes) {
            this.status = status;
            this.bytes = bytes;
        }
    }

    // ------------------------------------------------------------------ TLS material

    private SSLContext buildSslContext() {
        try {
            byte[] chainPem = readAsset("quasar/fullchain.pem");
            byte[] keyPem = readAsset("quasar/quasar-all.key");

            List<X509Certificate> chain = parseCertificates(
                    new String(chainPem, StandardCharsets.US_ASCII));
            if (chain.isEmpty()) {
                throw new IllegalStateException("quasar/fullchain.pem contains no certificates");
            }
            for (X509Certificate cert : chain) {
                cert.checkValidity();
            }
            X509Certificate leaf = chain.get(0);
            PrivateKey privateKey = parsePrivateKey(
                    new String(keyPem, StandardCharsets.US_ASCII), leaf);

            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(null, null);
            char[] password = new char[0];
            keyStore.setKeyEntry("quasar", privateKey, password,
                    chain.toArray(new Certificate[0]));

            KeyManagerFactory keyManagers =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keyStore, password);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(keyManagers.getKeyManagers(), null, null);
            System.out.println("QUASAR TLS ready: key=" + privateKey.getAlgorithm()
                    + " chain=" + chain.size()
                    + " subject=" + leaf.getSubjectX500Principal().getName());
            return sslContext;
        } catch (Exception e) {
            System.out.println("QUASAR TLS setup failed: " + e);
            throw new IllegalStateException(
                    "QuasarServer TLS setup failed (assets/quasar/fullchain.pem + "
                            + "quasar-all.key): " + e.getMessage(), e);
        }
    }

    private byte[] readAsset(String name) throws IOException {
        if (context == null) {
            throw new IllegalStateException("Context required to load asset " + name);
        }
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static List<X509Certificate> parseCertificates(String pem) throws Exception {
        List<X509Certificate> certificates = new ArrayList<>();
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        int from = 0;
        while (true) {
            int begin = pem.indexOf("-----BEGIN CERTIFICATE-----", from);
            if (begin < 0) {
                break;
            }
            int end = pem.indexOf("-----END CERTIFICATE-----", begin);
            if (end < 0) {
                break;
            }
            String base64 = pem.substring(begin + 27, end);
            byte[] der = Base64.getMimeDecoder().decode(base64);
            certificates.add((X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(der)));
            from = end + 25;
        }
        return certificates;
    }

    private static PrivateKey parsePrivateKey(String pem, X509Certificate cert) {
        String label = pemLabel(pem);
        byte[] der = pemBlock(pem);
        if (der == null) {
            throw new IllegalStateException("quasar-all.key contains no PEM private key block");
        }

        boolean pkcs8 = label == null || label.equals("PRIVATE KEY");
        if (pkcs8) {
            PrivateKey key = tryKeySpec(new PKCS8EncodedKeySpec(der), "RSA");
            if (key == null) {
                key = tryKeySpec(new PKCS8EncodedKeySpec(der), "EC");
            }
            if (key == null) {
                key = tryKeySpec(new X509EncodedKeySpec(der), "RSA");
            }
            if (key == null) {
                key = tryKeySpec(new X509EncodedKeySpec(der), "EC");
            }
            if (key != null) {
                return key;
            }
        }
        if (label == null || label.equals("EC PRIVATE KEY") || label.equals("PRIVATE KEY")) {
            PrivateKey key = tryEcPrivateKey(der, cert);
            if (key != null) {
                return key;
            }
        }
        if (label == null || label.equals("RSA PRIVATE KEY") || label.equals("PRIVATE KEY")) {
            PrivateKey key = tryRsaPkcs1(der);
            if (key != null) {
                return key;
            }
        }
        throw new IllegalStateException("Unsupported private key in quasar-all.key"
                + " (PEM label: " + label + ", certificate key: "
                + (cert != null ? cert.getPublicKey().getAlgorithm() : "unknown") + ")");
    }

    private static PrivateKey tryKeySpec(KeySpec spec, String algorithm) {
        try {
            return KeyFactory.getInstance(algorithm).generatePrivate(spec);
        } catch (Exception e) {
            return null;
        }
    }

    /** SEC1 {@code EC PRIVATE KEY}: curve parameters come from the certificate public key. */
    private static PrivateKey tryEcPrivateKey(byte[] der, X509Certificate cert) {
        if (cert == null || !(cert.getPublicKey() instanceof ECPublicKey)) {
            return null;
        }
        try {
            ECParameterSpec parameters = ((ECPublicKey) cert.getPublicKey()).getParams();
            DerReader reader = new DerReader(der);
            reader.readSequence();
            reader.readInteger();
            byte[] scalar = reader.readOctetString();
            return KeyFactory.getInstance("EC").generatePrivate(
                    new ECPrivateKeySpec(new BigInteger(1, scalar), parameters));
        } catch (Exception e) {
            return null;
        }
    }

    /** PKCS#1 {@code RSA PRIVATE KEY}. */
    private static PrivateKey tryRsaPkcs1(byte[] der) {
        try {
            DerReader reader = new DerReader(der);
            reader.readSequence();
            reader.readInteger();
            BigInteger modulus = reader.readInteger();
            BigInteger publicExponent = reader.readInteger();
            BigInteger privateExponent = reader.readInteger();
            BigInteger primeP = reader.readInteger();
            BigInteger primeQ = reader.readInteger();
            BigInteger primeExponentP = reader.readInteger();
            BigInteger primeExponentQ = reader.readInteger();
            BigInteger crtCoefficient = reader.readInteger();
            return KeyFactory.getInstance("RSA").generatePrivate(new RSAPrivateCrtKeySpec(
                    modulus, publicExponent, privateExponent, primeP, primeQ,
                    primeExponentP, primeExponentQ, crtCoefficient));
        } catch (Exception e) {
            return null;
        }
    }

    private static String pemLabel(String pem) {
        int begin = pem.indexOf("-----BEGIN ");
        if (begin < 0) {
            return null;
        }
        int end = pem.indexOf("-----", begin + 11);
        if (end < 0) {
            return null;
        }
        return pem.substring(begin + 11, end).trim();
    }

    private static byte[] pemBlock(String pem) {
        String label = pemLabel(pem);
        if (label == null) {
            return null;
        }
        String beginMarker = "-----BEGIN " + label + "-----";
        String endMarker = "-----END " + label + "-----";
        int begin = pem.indexOf(beginMarker);
        int end = begin < 0 ? -1 : pem.indexOf(endMarker, begin);
        if (begin < 0 || end < 0) {
            return null;
        }
        String base64 = pem.substring(begin + beginMarker.length(), end);
        try {
            return Base64.getMimeDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Just enough DER to pull integers/octet strings out of a private key. */
    private static final class DerReader {
        private final byte[] data;
        private int position;
        private int end;

        DerReader(byte[] data) {
            this.data = data;
            this.position = 0;
            this.end = data.length;
        }

        void readSequence() throws IOException {
            int tag = readByte();
            if (tag != 0x30) {
                throw new IOException("expected SEQUENCE, got tag " + tag);
            }
            int length = readLength();
            if (length < 0 || length > end - position) {
                throw new IOException("truncated SEQUENCE");
            }
            end = position + length;
        }

        BigInteger readInteger() throws IOException {
            int tag = readByte();
            if (tag != 0x02) {
                throw new IOException("expected INTEGER, got tag " + tag);
            }
            return new BigInteger(readBytes(readLength()));
        }

        byte[] readOctetString() throws IOException {
            int tag = readByte();
            if (tag != 0x04) {
                throw new IOException("expected OCTET STRING, got tag " + tag);
            }
            return readBytes(readLength());
        }

        private int readByte() throws IOException {
            if (position >= end) {
                throw new IOException("truncated DER value");
            }
            return data[position++] & 0xFF;
        }

        private int readLength() throws IOException {
            int first = readByte();
            if ((first & 0x80) == 0) {
                return first;
            }
            int count = first & 0x7F;
            if (count == 0 || count > 3) {
                throw new IOException("unsupported DER length");
            }
            int length = 0;
            for (int i = 0; i < count; i++) {
                length = (length << 8) | readByte();
            }
            return length;
        }

        private byte[] readBytes(int length) throws IOException {
            if (length < 0 || length > end - position) {
                throw new IOException("truncated DER value");
            }
            byte[] value = new byte[length];
            System.arraycopy(data, position, value, 0, length);
            position += length;
            return value;
        }
    }

    // ------------------------------------------------------------------ misc

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // Nothing useful to do while shutting down.
            }
        }
    }

    private static final class WorkerThreadFactory implements ThreadFactory {
        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "quasar-worker-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
