package dev.openstation.installer.ota;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.StatFs;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Storage, verification and random access for the official Station Max firmware
 * package {@code 5000000921.zip} (883,745,882 bytes, SHA-256 {@code 8bb2df…}).
 *
 * <p>The file lives in app-specific external storage ({@code ota/} under
 * {@link Context#getExternalFilesDir(String)}). Integrity is size + SHA-256; a tiny
 * {@code 5000000921.zip.verified} marker records the verified size and hash, so
 * {@link #isReady()} never has to hash the 884 MB file.
 *
 * <p>{@link #open(long)} lets the local Quasar HTTPS server stream arbitrary ranges.
 * Each call opens its own {@link RandomAccessFile}, so concurrent readers are safe.
 */
public final class OtaRepository {
    private static final String TAG = "OtaRepository";

    public static final String FILE_NAME = "5000000921.zip";
    public static final long EXPECTED_SIZE = 883745882L;
    public static final String EXPECTED_SHA256 =
            "8bb2df2f34ab09b81017b56c511e4fd32178cd30248f92a1c2fc0f389ae13eee";
    public static final String OFFICIAL_URL =
            "https://quasar.s3.yandex.net/yandexstation_2/ota/user/6b08cebf-8f4d-413a-931c-6f5cacdb93f7/5000000921.zip";

    private static final int BUFFER_SIZE = 1024 * 1024;
    private static final String PART_SUFFIX = ".part";
    private static final String VERIFIED_SUFFIX = ".verified";
    private static final String VERIFIED_TMP_SUFFIX = ".verified.tmp";
    /** Previous copy kept during a replacement so a failed move can be undone. */
    private static final String BAK_SUFFIX = ".bak";

    /** Cached CRC32 keyed by (path, size, lastModified). */
    private static volatile CrcCache crcCache;

    private final Context context;
    private final File dir;

    public OtaRepository(Context ctx) {
        Context app = ctx.getApplicationContext();
        this.context = app != null ? app : ctx;
        File base = this.context.getExternalFilesDir("ota");
        if (base == null) {
            Log.w(TAG, "Внешнее хранилище недоступно, использую внутренний каталог приложения");
            base = new File(this.context.getFilesDir(), "ota");
        }
        this.dir = base;
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            Log.w(TAG, "Не удалось создать каталог прошивки: " + dir.getAbsolutePath());
        }
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    /** The firmware ZIP ({@code ota/5000000921.zip}). */
    public File file() {
        return new File(dir, FILE_NAME);
    }

    /** In-progress download: {@code 5000000921.zip.part}. */
    File partFile() {
        return new File(dir, FILE_NAME + PART_SUFFIX);
    }

    /** Marker written only after a successful size + SHA-256 verification. */
    File verifiedFile() {
        return new File(dir, FILE_NAME + VERIFIED_SUFFIX);
    }

    private File verifiedTmpFile() {
        return new File(dir, FILE_NAME + VERIFIED_TMP_SUFFIX);
    }

    /** Size of the finished file, or 0 when it does not exist yet. */
    public long length() {
        File f = file();
        return f.isFile() ? f.length() : 0L;
    }

    /**
     * Free bytes on the volume that holds the firmware files. Returns
     * {@link Long#MAX_VALUE} when the filesystem cannot be queried, so a broken
     * StatFs never blocks a download by itself.
     */
    long availableBytes() {
        try {
            return new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось определить свободное место: " + msg(e));
            return Long.MAX_VALUE;
        }
    }

    /**
     * Cheap readiness check for the UI thread: file exists, size matches, and the
     * {@code .verified} marker records that exact size and hash. Never hashes data.
     */
    public boolean isReady() {
        File f = file();
        if (!f.isFile()) {
            return false;
        }
        long size = f.length();
        if (size != EXPECTED_SIZE) {
            return false;
        }
        File marker = verifiedFile();
        if (!marker.isFile()) {
            return false;
        }
        return markerMatches(readSmall(marker), size, f.lastModified());
    }

    /**
     * Opens the firmware at {@code offset} for reading. Every call uses its own
     * {@link RandomAccessFile}; callers may read concurrently. The returned stream
     * closes the underlying file when closed.
     */
    public InputStream open(long offset) throws IOException {
        File f = file();
        if (!f.isFile()) {
            throw new FileNotFoundException("Файл прошивки не найден: " + f.getAbsolutePath());
        }
        long size = f.length();
        if (offset < 0L || offset > size) {
            throw new IOException("Смещение " + offset + " вне файла прошивки (размер "
                    + size + " байт)");
        }
        final RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            FileChannel channel = raf.getChannel();
            channel.position(offset);
            InputStream in = Channels.newInputStream(channel);
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        raf.close();
                    }
                }
            };
        } catch (IOException e) {
            try {
                raf.close();
            } catch (IOException ignored) {
                // Closing a half-open file failed; the original error is what matters.
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------
    // Verification
    // ------------------------------------------------------------------

    /**
     * CRC32 of the firmware (unsigned, as a long), cached across calls. Used by the
     * fake Quasar server's {@code /check_updates} answer. Aborts with
     * {@link java.io.InterruptedIOException} when the calling thread is interrupted
     * (SetupOrchestrator.cancel() interrupts the worker, so "Cancel" does not wait
     * for the full 884 MB read).
     */
    public long crc32() throws IOException {
        File f = file();
        if (!f.isFile()) {
            throw new FileNotFoundException("Файл прошивки не найден: " + f.getAbsolutePath());
        }
        String path = f.getAbsolutePath();
        long size = f.length();
        long lastModified = f.lastModified();
        CrcCache cached = crcCache;
        if (cached != null && cached.matches(path, size, lastModified)) {
            return cached.crc;
        }
        CRC32 crc = new CRC32();
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (Thread.currentThread().isInterrupted()) {
                    // SetupOrchestrator.cancel() interrupts this thread; do not make
                    // the user wait for the full 884 MB read before teardown starts.
                    throw new java.io.InterruptedIOException("Вычисление CRC32 прервано");
                }
                crc.update(buf, 0, n);
            }
        }
        long value = crc.getValue();
        crcCache = new CrcCache(path, size, lastModified, value);
        return value;
    }

    /**
     * Full size + SHA-256 verification. On success writes the {@code .verified}
     * marker and returns true; on a size or hash mismatch removes any stale marker
     * and returns false. Run this off the UI thread — it reads the whole file.
     */
    public synchronized boolean verify() throws IOException {
        File f = file();
        if (!f.isFile()) {
            throw new FileNotFoundException("Файл прошивки не найден: " + f.getAbsolutePath());
        }
        File marker = verifiedFile();
        long size = f.length();
        if (size != EXPECTED_SIZE) {
            Log.w(TAG, "Размер файла прошивки не совпал: " + size + " != " + EXPECTED_SIZE);
            marker.delete();
            return false;
        }
        String sha = verifyFile(f);
        if (!EXPECTED_SHA256.equalsIgnoreCase(sha)) {
            Log.w(TAG, "SHA-256 файла прошивки не совпал: " + sha);
            marker.delete();
            return false;
        }
        writeMarker(size, sha);
        Log.i(TAG, "Прошивка проверена: " + size + " байт, SHA-256 " + sha);
        return true;
    }

    // ------------------------------------------------------------------
    // Import / delete
    // ------------------------------------------------------------------

    /**
     * Imports a user-selected firmware file through SAF, then verifies it. The copy
     * is written to {@code .part} and hashed before it can replace anything, so a
     * failed import never damages a previously verified cached file.
     */
    public void importFrom(Uri uri) throws IOException {
        if (uri == null) {
            throw new IOException("Файл прошивки не выбран");
        }
        File part = partFile();
        long available = availableBytes();
        // The import truncates the existing .part first, so its blocks count as free.
        // Saturate: availableBytes() returns Long.MAX_VALUE on a StatFs failure, and
        // adding part.length() to it would overflow into a negative "free space".
        if (part.isFile()) {
            long partLength = part.length();
            if (partLength > 0L) {
                available = available > Long.MAX_VALUE - partLength
                        ? Long.MAX_VALUE : available + partLength;
            }
        }
        if (available < EXPECTED_SIZE) {
            throw new IOException("Недостаточно места для прошивки: нужно " + EXPECTED_SIZE
                    + " байт, свободно " + available + " байт");
        }
        ContentResolver resolver = context.getContentResolver();
        InputStream source;
        try {
            source = resolver.openInputStream(uri);
        } catch (IOException e) {
            throw new IOException("Не удалось открыть выбранный файл: " + msg(e), e);
        } catch (SecurityException e) {
            throw new IOException("Нет доступа к выбранному файлу: " + msg(e), e);
        }
        if (source == null) {
            throw new IOException("Не удалось открыть выбранный файл (провайдер вернул пустой поток)");
        }

        try (InputStream in = source; FileOutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[BUFFER_SIZE];
            long written = 0L;
            int n;
            while ((n = in.read(buf)) > 0) {
                written += n;
                // The picker accepts */*: stop a multi-GB mispick before it fills storage.
                if (written > EXPECTED_SIZE) {
                    throw new IOException("Файл больше " + EXPECTED_SIZE + " байт");
                }
                out.write(buf, 0, n);
            }
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            part.delete();
            throw new IOException("Не удалось скопировать файл прошивки: " + msg(e), e);
        } catch (RuntimeException e) {
            part.delete();
            throw new IOException("Не удалось скопировать файл прошивки: " + msg(e), e);
        }

        long size = part.length();
        if (size != EXPECTED_SIZE) {
            part.delete();
            throw new IOException("Неверный размер файла прошивки: ожидалось "
                    + EXPECTED_SIZE + " байт, получено " + size + " байт");
        }

        // Hash the copy before it can replace anything: a same-size but corrupt
        // file must never destroy a previously verified firmware. moveReplacing()
        // keeps the old file as .bak until the new one is in place.
        String sha;
        try {
            sha = verifyFile(part);
        } catch (IOException e) {
            part.delete();
            throw new IOException("Не удалось проверить файл прошивки: " + msg(e), e);
        }
        if (!EXPECTED_SHA256.equalsIgnoreCase(sha)) {
            part.delete();
            throw new IOException("SHA-256 не совпал: выбранный файл не является официальной "
                    + "прошивкой " + FILE_NAME);
        }

        // Drop the old marker before replacing the file: a stale marker must never
        // bless a newly moved file. The bytes just hashed are the same inode the
        // rename moves, so the marker is written without re-reading the file.
        verifiedFile().delete();
        moveReplacing(part, file());
        writeMarker(EXPECTED_SIZE, sha);
        Log.i(TAG, "Прошивка импортирована и проверена: " + EXPECTED_SIZE
                + " байт, SHA-256 " + sha);
    }

    /** Removes the firmware, the partial download and the verification marker. */
    public void delete() {
        file().delete();
        partFile().delete();
        verifiedFile().delete();
        verifiedTmpFile().delete();
        bakFile(file()).delete();
        bakFile(verifiedFile()).delete();
        crcCache = null;
    }

    // ------------------------------------------------------------------
    // Package-private plumbing for OtaDownloader
    // ------------------------------------------------------------------

    /**
     * Moves a fully downloaded {@code .part} into place, then verifies it. Returns
     * false (and removes the bad file) when the SHA-256 does not match.
     */
    boolean promotePartAndVerify() throws IOException {
        File part = partFile();
        if (!part.isFile()) {
            throw new FileNotFoundException("Файл прошивки не найден: " + part.getAbsolutePath());
        }
        long size = part.length();
        if (size != EXPECTED_SIZE) {
            throw new IOException("Неверный размер файла прошивки: ожидалось "
                    + EXPECTED_SIZE + " байт, получено " + size + " байт");
        }
        verifiedFile().delete();
        moveReplacing(part, file());
        if (!verify()) {
            file().delete();
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Moves {@code src} to {@code dst}. An existing {@code dst} is renamed to
     * {@code dst.bak} first and restored when the move of {@code src} fails, so a
     * failed replacement never deletes the previous file before the new one is in
     * place. A leftover {@code .bak} from a crash is restored when {@code dst} is
     * missing and dropped when {@code dst} is already present.
     */
    private static void moveReplacing(File src, File dst) throws IOException {
        File bak = bakFile(dst);
        if (bak.isFile()) {
            if (!dst.exists()) {
                if (!bak.renameTo(dst)) {
                    throw new IOException("Не удалось восстановить файл прошивки: "
                            + bak.getAbsolutePath() + " -> " + dst.getAbsolutePath());
                }
            } else if (!bak.delete() && bak.exists()) {
                Log.w(TAG, "Не удалось удалить старую резервную копию: " + bak);
            }
        }

        boolean hadDst = dst.exists();
        if (hadDst && !dst.renameTo(bak)) {
            throw new IOException("Не удалось сохранить резервную копию: "
                    + dst.getAbsolutePath());
        }
        try {
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Log.d(TAG, "Атомарное переименование не поддерживается, использую обычное");
                Files.move(src.toPath(), dst.toPath());
            }
        } catch (IOException e) {
            if (hadDst && !bak.renameTo(dst)) {
                Log.w(TAG, "Не удалось восстановить резервную копию: "
                        + bak.getAbsolutePath() + " -> " + dst.getAbsolutePath());
            }
            throw new IOException("Не удалось переименовать файл прошивки: "
                    + src.getName() + " -> " + dst.getName() + " (" + msg(e) + ")", e);
        }
        if (hadDst && !bak.delete() && bak.exists()) {
            Log.w(TAG, "Не удалось удалить резервную копию: " + bak);
        }
    }

    private static File bakFile(File f) {
        return new File(f.getPath() + BAK_SUFFIX);
    }

    private void writeMarker(long size, String sha) throws IOException {
        File tmp = verifiedTmpFile();
        long lastModified = file().lastModified();
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(("size=" + size + "\nsha256=" + sha + "\nlastModified=" + lastModified + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        moveReplacing(tmp, verifiedFile());
    }

    private static boolean markerMatches(String text, long size, long lastModified) {
        if (text == null) {
            return false;
        }
        Long markerSize = null;
        Long markerModified = null;
        String markerSha = null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("size=")) {
                try {
                    markerSize = Long.parseLong(line.substring("size=".length()).trim());
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (line.startsWith("sha256=")) {
                markerSha = line.substring("sha256=".length()).trim();
            } else if (line.startsWith("lastModified=")) {
                try {
                    markerModified = Long.parseLong(
                            line.substring("lastModified=".length()).trim());
                } catch (NumberFormatException e) {
                    return false;
                }
            }
        }
        return markerSize != null && markerSize == size
                && markerModified != null && markerModified == lastModified
                && EXPECTED_SHA256.equalsIgnoreCase(markerSha);
    }

    private static String readSmall(File f) {
        long length = Math.min(f.length(), 4096L);
        if (length <= 0L) {
            return null;
        }
        byte[] buf = new byte[(int) length];
        int off = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        } catch (IOException e) {
            return null;
        }
        return new String(buf, 0, off, StandardCharsets.UTF_8);
    }

    /**
     * Full size + SHA-256 check of an arbitrary file, without marker side effects.
     * Returns the computed hex digest when the file has {@link #EXPECTED_SIZE} bytes
     * (the caller compares it with {@link #EXPECTED_SHA256}), or {@code null} when it
     * is missing or has a different size.
     */
    private static String verifyFile(File f) throws IOException {
        if (!f.isFile() || f.length() != EXPECTED_SIZE) {
            return null;
        }
        return sha256(f);
    }

    private static String sha256(File f) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 недоступен на этом устройстве", e);
        }
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Проверка SHA-256 отменена");
                }
                digest.update(buf, 0, n);
            }
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String msg(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    private static final class CrcCache {
        final String path;
        final long size;
        final long lastModified;
        final long crc;

        CrcCache(String path, long size, long lastModified, long crc) {
            this.path = path;
            this.size = size;
            this.lastModified = lastModified;
            this.crc = crc;
        }

        boolean matches(String otherPath, long otherSize, long otherLastModified) {
            return size == otherSize && lastModified == otherLastModified
                    && path.equals(otherPath);
        }
    }
}
