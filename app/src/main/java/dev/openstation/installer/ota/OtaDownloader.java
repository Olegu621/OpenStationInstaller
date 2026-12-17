package dev.openstation.installer.ota;

import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resumable background download of the official Station Max firmware
 * ({@link OtaRepository#OFFICIAL_URL}) into an {@link OtaRepository}.
 *
 * <p>Data is written to {@code 5000000921.zip.part}. When a partial file exists the
 * request is resumed with {@code Range: bytes=<len>-}; a server that answers 200
 * (range ignored) restarts from zero. The finished file is fsync'ed, renamed into
 * place only when its size is exactly {@link OtaRepository#EXPECTED_SIZE}, and then
 * SHA-256 verified.
 *
 * <p>All callbacks are delivered on the download thread. {@link #cancel()} stops the
 * worker and keeps the partial file for the next {@link #start()}, but fires no
 * terminal callback; a failed run reports {@link Listener#onError(Exception)}.
 */
public final class OtaDownloader {
    public interface Listener {
        void onProgress(long read, long total);

        void onDone();

        void onError(Exception e);
    }

    private static final String TAG = "OtaDownloader";
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final long REPORT_INTERVAL_NS = 200_000_000L;

    private final OtaRepository repo;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private volatile HttpURLConnection connection;
    private volatile Thread worker;
    private volatile long lastReportNs;

    public OtaDownloader(OtaRepository repo, Listener listener) {
        if (repo == null) {
            throw new NullPointerException("repo == null");
        }
        if (listener == null) {
            throw new NullPointerException("listener == null");
        }
        this.repo = repo;
        this.listener = listener;
    }

    /** Starts the download on a daemon thread; ignored when already running. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "start(): загрузка уже идёт");
            return;
        }
        cancelled.set(false);
        lastReportNs = 0L;
        try {
            Thread t = new Thread(this::run, "ota-downloader");
            t.setDaemon(true);
            worker = t;
            t.start();
        } catch (Throwable t) {
            // A failed thread start must not leave running=true forever (Cancel would
            // then poll forever and no terminal callback would ever be delivered).
            worker = null;
            running.set(false);
            notifyError(t instanceof Exception ? (Exception) t
                    : new RuntimeException("Не удалось запустить загрузку: " + t, t));
        }
    }

    /**
     * Stops the download. The {@code .part} file is kept so the next start resumes;
     * no {@code onDone}/{@code onError} callback is fired for a cancelled run.
     */
    public void cancel() {
        cancelled.set(true);
        HttpURLConnection conn = connection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
                // Best effort: disconnect only unblocks a pending read.
            }
        }
        Thread t = worker;
        if (t != null) {
            t.interrupt();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /** True after {@link #cancel()} was called for this run. */
    public boolean isCancelled() {
        return cancelled.get();
    }

    // ------------------------------------------------------------------
    // Worker
    // ------------------------------------------------------------------

    private void run() {
        boolean done = false;
        Exception error = null;
        try {
            try {
                if (repo.isReady()) {
                    Log.i(TAG, "Прошивка уже загружена и проверена");
                    done = true;
                } else {
                    done = downloadOrVerifyExisting();
                }
            } catch (Exception e) {
                if (cancelled.get()) {
                    Log.d(TAG, "Загрузка отменена");
                } else {
                    error = e;
                }
            } finally {
                connection = null;
                worker = null;
            }
        } catch (Throwable t) {
            // An Error must still finish the run: running=false in the finally below
            // and a terminal callback keep the UI from locking up forever.
            connection = null;
            worker = null;
            if (!cancelled.get()) {
                error = t instanceof Exception ? (Exception) t
                        : new RuntimeException("Сбой загрузки прошивки: " + t, t);
                Log.e(TAG, "Сбой загрузки прошивки", t);
            }
        }

        try {
            if (cancelled.get()) {
                Log.d(TAG, "Загрузка отменена");
            } else if (done) {
                notifyProgress(OtaRepository.EXPECTED_SIZE, OtaRepository.EXPECTED_SIZE, true);
                notifyDone();
            } else if (error != null) {
                notifyError(error);
            }
        } finally {
            running.set(false);
        }
    }

    private boolean downloadOrVerifyExisting() throws IOException {
        // A complete file without the marker: verify in place instead of re-downloading.
        File target = repo.file();
        if (target.isFile() && target.length() == OtaRepository.EXPECTED_SIZE) {
            if (repo.verify()) {
                return true;
            }
            Log.w(TAG, "Файл прошивки не прошёл проверку, удаляю: " + target);
            target.delete();
        }

        File part = repo.partFile();
        long existing = part.isFile() ? part.length() : 0L;
        if (existing > OtaRepository.EXPECTED_SIZE) {
            Log.w(TAG, "Частичный файл больше ожидаемого размера, начинаю заново");
            part.delete();
            existing = 0L;
        }
        if (existing == OtaRepository.EXPECTED_SIZE) {
            // Download completed earlier but the process died before the rename.
            Log.i(TAG, "Частичный файл уже полного размера, проверяю");
            finish(part);
            return true;
        }
        if (cancelled.get()) {
            return false;
        }
        long needed = OtaRepository.EXPECTED_SIZE - existing;
        long available = repo.availableBytes();
        if (available < needed) {
            throw new IOException("Недостаточно места для прошивки: нужно ещё "
                    + needed + " байт, свободно " + available + " байт");
        }
        download(part, existing);
        if (cancelled.get()) {
            return false;
        }
        finish(part);
        return true;
    }

    private void download(File part, long existing) throws IOException {
        HttpURLConnection conn;
        try {
            conn = (HttpURLConnection) new URL(OtaRepository.OFFICIAL_URL).openConnection();
        } catch (IOException e) {
            throw new IOException("Неверный адрес сервера прошивки: " + msg(e), e);
        }
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", "OpenStationInstaller/1.0");
        if (existing > 0L) {
            conn.setRequestProperty("Range", "bytes=" + existing + "-");
        }
        connection = conn;
        try {
            if (cancelled.get()) {
                return;
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (IOException e) {
                throw new IOException("Не удалось подключиться к серверу прошивки: " + msg(e), e);
            }
            if (cancelled.get()) {
                return;
            }

            long total;
            long written;
            boolean append;
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                ContentRange range = parseContentRange(conn.getHeaderField("Content-Range"));
                if (range == null || range.start != existing) {
                    part.delete();
                    throw new IOException("Сервер вернул неожиданный диапазон докачки"
                            + (range == null ? ""
                                    : " (начало " + range.start + ", ожидалось " + existing + ")")
                            + ". Повторите загрузку.");
                }
                long expectedEnd = OtaRepository.EXPECTED_SIZE - 1L;
                if (range.end != expectedEnd
                        || (range.total > 0L && range.total != OtaRepository.EXPECTED_SIZE)) {
                    // A short or foreign 206 ends the transfer before the whole file;
                    // resuming would ask for the same capped/foreign range again.
                    part.delete();
                    throw new IOException("Сервер вернул диапазон " + range.start + "-"
                            + range.end + (range.total > 0L ? "/" + range.total : "/*")
                            + " вместо " + existing + "-" + expectedEnd + "/"
                            + OtaRepository.EXPECTED_SIZE
                            + ". Частичный файл удалён, повторите загрузку.");
                }
                total = range.total > 0L ? range.total : OtaRepository.EXPECTED_SIZE;
                written = existing;
                append = true;
                Log.i(TAG, "Докачка с " + existing + " байта, всего " + total);
            } else if (code == HttpURLConnection.HTTP_OK) {
                long announced = conn.getContentLengthLong();
                if (announced != OtaRepository.EXPECTED_SIZE) {
                    // A 200 that is not the exact expected entity (error page, replaced,
                    // shortened or unknown-length response) must never be kept as a
                    // resume prefix.
                    part.delete();
                    throw new IOException((announced < 0L
                            ? "Сервер не сообщил размер файла прошивки"
                            : "Сервер вернул " + announced + " байт вместо "
                            + OtaRepository.EXPECTED_SIZE)
                            + " — это не файл прошивки. "
                            + "Частичный файл удалён, повторите загрузку.");
                }
                if (existing > 0L) {
                    Log.i(TAG, "Сервер не поддерживает докачку, начинаю заново");
                }
                total = OtaRepository.EXPECTED_SIZE;
                written = 0L;
                append = false;
            } else if (code == 416) {
                part.delete();
                throw new IOException("Сервер отклонил докачку (HTTP 416). "
                        + "Частичный файл удалён, повторите загрузку.");
            } else {
                throw new IOException("Сервер прошивки ответил HTTP " + code + reason(conn));
            }

            InputStream in;
            try {
                in = conn.getInputStream();
            } catch (IOException e) {
                throw new IOException("Сервер прошивки не отдал данные (HTTP " + code + "): "
                        + msg(e), e);
            }
            if (cancelled.get()) {
                // Do not truncate a resumable .part file just to stop immediately.
                closeQuietly(in);
                return;
            }
            FileOutputStream out;
            try {
                out = new FileOutputStream(part, append);
            } catch (IOException e) {
                closeQuietly(in);
                throw new IOException("Не удалось открыть файл прошивки для записи: "
                        + msg(e), e);
            }

            notifyProgress(written, total, true);
            try {
                byte[] buf = new byte[BUFFER_SIZE];
                while (true) {
                    int n;
                    try {
                        n = in.read(buf);
                    } catch (IOException e) {
                        throw new IOException("Загрузка прервалась: " + msg(e)
                                + ". Частичный файл сохранён, повторите загрузку.", e);
                    }
                    if (n < 0) {
                        break;
                    }
                    if (n == 0) {
                        continue;
                    }
                    written += n;
                    if (written > OtaRepository.EXPECTED_SIZE) {
                        throw new IOException("Сервер передал больше данных, чем ожидается ("
                                + written + " > " + OtaRepository.EXPECTED_SIZE + " байт)");
                    }
                    try {
                        out.write(buf, 0, n);
                    } catch (IOException e) {
                        throw new IOException("Не удалось записать файл прошивки: "
                                + msg(e), e);
                    }
                    if (cancelled.get()) {
                        return;
                    }
                    notifyProgress(written, total, false);
                }
                try {
                    out.flush();
                    out.getFD().sync();
                } catch (IOException e) {
                    throw new IOException("Не удалось сохранить файл прошивки на диск: "
                            + msg(e), e);
                }
            } finally {
                closeQuietly(out);
                closeQuietly(in);
            }
        } finally {
            connection = null;
            try {
                conn.disconnect();
            } catch (Exception ignored) {
                // The socket may already be closed after a cancel().
            }
        }
    }

    /** Renames the complete {@code .part} into place and verifies size + SHA-256. */
    private void finish(File part) throws IOException {
        if (!part.isFile()) {
            throw new FileNotFoundException("Файл прошивки не найден: " + part.getAbsolutePath());
        }
        long size = part.length();
        if (size != OtaRepository.EXPECTED_SIZE) {
            throw new IOException("Неверный размер файла прошивки: ожидалось "
                    + OtaRepository.EXPECTED_SIZE + " байт, получено " + size
                    + " байт. Повторите загрузку — она продолжится с сохранённого места.");
        }
        if (!repo.promotePartAndVerify()) {
            throw new IOException("SHA-256 не совпал: скачанный файл прошивки повреждён. "
                    + "Повторите загрузку.");
        }
    }

    // ------------------------------------------------------------------
    // HTTP helpers
    // ------------------------------------------------------------------

    private static final class ContentRange {
        final long start;
        final long end;
        final long total;

        ContentRange(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    /** Parses {@code bytes <start>-<end>/<total>}; total is -1 for {@code *}. */
    private static ContentRange parseContentRange(String header) {
        if (header == null) {
            return null;
        }
        String h = header.trim();
        if (!h.startsWith("bytes ")) {
            return null;
        }
        h = h.substring("bytes ".length()).trim();
        int dash = h.indexOf('-');
        int slash = h.indexOf('/');
        if (dash <= 0 || slash <= dash) {
            return null;
        }
        try {
            long start = Long.parseLong(h.substring(0, dash).trim());
            long end = Long.parseLong(h.substring(dash + 1, slash).trim());
            String t = h.substring(slash + 1).trim();
            long total = "*".equals(t) ? -1L : Long.parseLong(t);
            return new ContentRange(start, end, total);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String reason(HttpURLConnection conn) {
        try {
            String r = conn.getResponseMessage();
            return (r == null || r.isEmpty()) ? "" : " " + r;
        } catch (Exception e) {
            return "";
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // Nothing useful to do with a close failure here.
            }
        }
    }

    private static String msg(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    // ------------------------------------------------------------------
    // Listener callbacks
    // ------------------------------------------------------------------

    private void notifyProgress(long read, long total, boolean force) {
        long now = System.nanoTime();
        if (!force && now - lastReportNs < REPORT_INTERVAL_NS) {
            return;
        }
        lastReportNs = now;
        try {
            listener.onProgress(read, total);
        } catch (Exception e) {
            Log.w(TAG, "listener.onProgress", e);
        }
    }

    private void notifyDone() {
        try {
            listener.onDone();
        } catch (Exception e) {
            Log.w(TAG, "listener.onDone", e);
        }
    }

    private void notifyError(Exception e) {
        try {
            listener.onError(e);
        } catch (Exception ignored) {
            // A throwing listener must not mask the original failure.
        }
    }
}
