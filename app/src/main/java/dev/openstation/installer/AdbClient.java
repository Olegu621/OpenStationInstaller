package dev.openstation.installer;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;

/**
 * Minimal ADB host implementation (direct USB-less connection to adbd :5555).
 *
 * Supports: RSA authentication, shell v2 (with stdin/stdout/stderr/exit code),
 * sync push. No adb server, no native binaries — pure Java so the installer
 * runs on any phone ABI.
 */
final class AdbClient implements Closeable {
    static final int DEFAULT_PORT = 5555;

    private static final int A_VERSION = 0x01000001;
    private static final int A_CNXN = 0x4e584e43; // CNXN
    private static final int A_AUTH = 0x48545541; // AUTH
    private static final int A_OPEN = 0x4e45504f; // OPEN
    private static final int A_OKAY = 0x59414b4f; // OKAY
    private static final int A_CLSE = 0x45534c43; // CLSE
    private static final int A_WRTE = 0x45545257; // WRTE
    private static final int A_STLS = 0x534c5453; // STLS

    interface Logger {
        void log(String line);
    }

    interface Progress {
        void progress(long done, long total);
    }

    static final class ShellResult {
        final int exitCode;
        final String stdout;
        final String stderr;

        ShellResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        boolean ok() {
            return exitCode == 0;
        }
    }

    private static final class Packet {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] data;

        Packet(int command, int arg0, int arg1, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    private static final class Channel {
        final int localId;
        volatile int remoteId;
        final LinkedBlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        final Semaphore okays = new Semaphore(0);
        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch closedLatch = new CountDownLatch(1);
        volatile boolean remoteClosed;

        Channel(int localId) {
            this.localId = localId;
        }
    }

    private static volatile boolean debug;
    private static final int WRITE_TIMEOUT_MS = 90_000;
    private static final Set<AdbClient> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "adb-write-watchdog");
                t.setDaemon(true);
                return t;
            });
    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final AdbCrypto crypto;
    private final Logger log;
    private final Map<Integer, Channel> channels = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Thread reader;
    private volatile IOException readerError;
    private volatile int maxPayload = 256 * 1024;
    private int nextChannelId = 1;

    private AdbClient(Socket socket, AdbCrypto crypto, Logger log) throws IOException {
        this.socket = socket;
        this.crypto = crypto;
        this.log = log;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        this.reader = new Thread(this::readLoop, "adb-reader");
        this.reader.setDaemon(true);
        ACTIVE.add(this);
    }

    /** Closes every live client; a cancelled install must not stay blocked in a socket read. */
    static void closeActive() {
        for (AdbClient client : ACTIVE) {
            client.close();
        }
    }

    static void setDebug(boolean enabled) {
        debug = enabled;
    }

    private void dbg(String line) {
        if (debug) {
            log.log("ADB· " + line);
        }
    }

    static AdbClient connect(String host, int port, AdbCrypto crypto, Logger log)
            throws IOException, Exception {
        return connect(host, port, crypto, log, 8000, 180_000);
    }

    static AdbClient connect(String host, int port, AdbCrypto crypto, Logger log,
                             int connectTimeoutMs, int authTimeoutMs)
            throws IOException, Exception {
        Socket s = new Socket();
        AdbClient client = null;
        try {
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(authTimeoutMs); // time allowed for the key prompt on the station
            client = new AdbClient(s, crypto, log);
            client.handshake(System.currentTimeMillis() + Math.max(1, authTimeoutMs));
            s.setSoTimeout(0);
            client.reader.start();
            return client;
        } catch (Exception e) {
            if (client != null) {
                client.close();
            } else {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
            throw e;
        }
    }

    private Packet readHandshakePacket(long deadlineMs) throws IOException {
        long remaining = deadlineMs - System.currentTimeMillis();
        if (remaining <= 0) {
            throw new SocketTimeoutException("ADB: таймаут рукопожатия");
        }
        socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
        return readPacket();
    }

    private void handshake(long deadlineMs) throws IOException, Exception {
        sendPacket(A_CNXN, A_VERSION, maxPayload,
                "host::features=shell_v2".getBytes(StandardCharsets.UTF_8));
        int tokens = 0;
        while (true) {
            Packet p = readHandshakePacket(deadlineMs);
            if (p.command == A_CNXN) {
                if (p.arg1 > 0) {
                    maxPayload = Math.min(maxPayload, p.arg1);
                }
                dbg("CNXN maxPayload=" + maxPayload + " version=0x" + Integer.toHexString(p.arg0));
                return;
            }
            if (p.command == A_AUTH) {
                if (p.arg0 == 1) { // AUTH_TOKEN
                    tokens++;
                    if (tokens == 1) {
                        log.log("ADB: станция требует авторизацию ключа");
                        sendPacket(A_AUTH, 2, 0, crypto.signToken(p.data));
                    } else {
                        log.log("ADB: ключ неизвестен, отправлен публичный. Подтвердите запрос на экране станции (ТВ): «Разрешить отладку по USB?»");
                        byte[] payload = (crypto.publicKeyString() + "\0").getBytes(StandardCharsets.UTF_8);
                        sendPacket(A_AUTH, 3, 0, payload);
                    }
                } else if (p.arg0 == 2) {
                    log.log("ADB: подпись принята");
                }
                continue;
            }
            if (p.command == A_STLS) {
                throw new IOException("ADB: станция требует TLS, этот протокол не поддерживается");
            }
        }
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                Packet p = readPacket();
                switch (p.command) {
                    case A_OKAY: {
                        Channel ch = channel(p.arg1);
                        if (ch != null) {
                            if (ch.remoteId == 0) {
                                ch.remoteId = p.arg0;
                            }
                            dbg("RX OKAY ch=" + p.arg1 + " rem=" + p.arg0);
                            ch.okays.release();
                            ch.opened.countDown();
                        } else {
                            dbg("RX OKAY for unknown ch=" + p.arg1);
                        }
                        break;
                    }
                    case A_WRTE: {
                        // Incoming WRTE: arg0 = sender id, arg1 = our local id.
                        Channel ch = channel(p.arg1);
                        if (ch != null) {
                            dbg("RX WRTE ch=" + p.arg1 + " len=" + p.data.length);
                            ch.packets.add(p.data);
                            sendPacket(A_OKAY, p.arg1, p.arg0, new byte[0]);
                        }
                        break;
                    }
                    case A_CLSE: {
                        Channel ch = channel(p.arg1);
                        if (ch == null) {
                            ch = channel(p.arg0);
                        }
                        if (ch != null) {
                            // CLSE is a close, not an acknowledgement: releasing a
                            // permit here would turn a dead channel into a fake ack.
                            dbg("RX CLSE ch=" + ch.localId);
                            ch.remoteClosed = true;
                            ch.closedLatch.countDown();
                            ch.opened.countDown();
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            readerError = e;
            for (Channel ch : channels.values()) {
                ch.remoteClosed = true;
                ch.closedLatch.countDown();
                ch.opened.countDown();
            }
        }
    }

    private Channel channel(int localId) {
        return channels.get(localId);
    }

    private Channel openChannel(String service) throws IOException, InterruptedException {
        if (closed.get() || readerError != null) {
            throw new IOException("ADB: соединение закрыто перед OPEN " + service + readerSuffix());
        }
        Channel ch;
        synchronized (this) {
            ch = new Channel(nextChannelId++);
            channels.put(ch.localId, ch);
        }
        if (closed.get() || readerError != null) {
            channels.remove(ch.localId);
            throw new IOException("ADB: соединение закрыто при OPEN " + service + readerSuffix());
        }
        try {
            sendPacket(A_OPEN, ch.localId, 0, service.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            channels.remove(ch.localId);
            throw e;
        }
        if (!ch.opened.await(20, TimeUnit.SECONDS)) {
            closeChannel(ch);
            throw new IOException("ADB: нет ответа на OPEN " + service + readerSuffix());
        }
        if (readerError != null || closed.get()) {
            closeChannel(ch);
            throw new IOException("ADB: соединение закрыто при OPEN " + service + readerSuffix());
        }
        if (ch.remoteId == 0) {
            closeChannel(ch);
            throw new IOException("ADB: станция не выдала идентификатор канала" + readerSuffix());
        }
        // The OKAY that completed OPEN is not an acknowledgement of a write.
        ch.okays.drainPermits();
        return ch;
    }

    private void closeChannel(Channel ch) {
        if (channels.remove(ch.localId) != null) {
            if (ch.remoteId != 0 && !closed.get()) {
                try {
                    sendPacket(A_CLSE, ch.localId, ch.remoteId, new byte[0]);
                } catch (IOException ignored) {
                }
            }
            ch.closedLatch.countDown();
        }
    }

    private void channelWrite(Channel ch, byte[] data) throws IOException, InterruptedException {
        if (ch.remoteClosed || readerError != null || closed.get()) {
            throw new IOException("ADB: канал " + ch.localId + " уже закрыт" + readerSuffix());
        }
        dbg("TX WRTE ch=" + ch.localId + " rem=" + ch.remoteId + " len=" + data.length);
        sendPacket(A_WRTE, ch.localId, ch.remoteId, data);
        // Wait in short slices so a CLSE/FIN that arrives while we wait is seen
        // immediately instead of blocking the caller for the full 90 s.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!ch.okays.tryAcquire(250, TimeUnit.MILLISECONDS)) {
            if (ch.remoteClosed || readerError != null || closed.get()) {
                throw new IOException("ADB: канал " + ch.localId
                        + " закрыт станцией до подтверждения записи" + readerSuffix());
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("ADB: запись не подтверждена станцией");
            }
        }
    }

    private String readerSuffix() {
        IOException err = readerError;
        if (err == null) {
            return "";
        }
        String msg = err.getMessage();
        String detail = (msg != null && !msg.isEmpty()) ? msg : err.getClass().getSimpleName();
        return " (" + detail + ")";
    }

    private void sendPacket(int command, int arg0, int arg1, byte[] data) throws IOException {
        byte[] packet = new byte[24 + data.length];
        putInt(packet, 0, command);
        putInt(packet, 4, arg0);
        putInt(packet, 8, arg1);
        putInt(packet, 12, data.length);
        putInt(packet, 16, crc32(data));
        putInt(packet, 20, command ^ 0xffffffff);
        System.arraycopy(data, 0, packet, 24, data.length);
        ScheduledFuture<?> guard = WATCHDOG.schedule(() -> {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Socket already closed by close().
            }
        }, WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            synchronized (writeLock) {
                out.write(packet);
                out.flush();
            }
        } finally {
            guard.cancel(false);
        }
    }

    private Packet readPacket() throws IOException {
        byte[] header = new byte[24];
        in.readFully(header);
        int command = getInt(header, 0);
        int arg0 = getInt(header, 4);
        int arg1 = getInt(header, 8);
        int length = getInt(header, 12);
        int magic = getInt(header, 20);
        if ((command ^ magic) != 0xffffffff) {
            throw new IOException("ADB: повреждён заголовок пакета");
        }
        if (length < 0 || length > 4 * 1024 * 1024) {
            throw new IOException("ADB: недопустимая длина пакета " + length);
        }
        byte[] data = new byte[length];
        if (length > 0) {
            in.readFully(data);
        }
        return new Packet(command, arg0, arg1, data);
    }

    private static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return (int) crc.getValue();
    }

    // ------------------------------------------------------------------
    // Shell (v2)
    // ------------------------------------------------------------------

    ShellResult shell(String command, int timeoutSec) throws IOException, InterruptedException {
        Channel ch = openChannel("shell,v2,raw:" + command);
        ShellFrames frames = new ShellFrames();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        final int[] exitCode = new int[]{-1};
        final boolean[] sawExit = new boolean[]{false};

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("ADB shell: тайм-аут " + timeoutSec + " с: " + command);
                }
                byte[] chunk = ch.packets.poll(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)),
                        TimeUnit.NANOSECONDS);
                if (chunk != null) {
                    frames.append(chunk);
                    frames.drain((id, buf, off, len) -> {
                        if (id == 1) {
                            stdout.write(buf, off, len);
                        } else if (id == 2) {
                            stderr.write(buf, off, len);
                        } else if (id == 3 && len >= 1) {
                            exitCode[0] = buf[off] & 0xff;
                            sawExit[0] = true;
                        }
                    });
                }
                if (sawExit[0]) {
                    break;
                }
                if (chunk == null && ch.remoteClosed) {
                    break;
                }
            }
        } finally {
            closeChannel(ch);
        }
        // No exit frame means the channel died (reboot, CLSE, dropped socket):
        // that is a failed command, never a successful one.
        return new ShellResult(sawExit[0] ? exitCode[0] : -1,
                stdout.toString("UTF-8"), stderr.toString("UTF-8"));
    }

    ShellStream openShellStream(String command) throws IOException, InterruptedException {
        Channel ch = openChannel("shell,v2,raw:" + command);
        return new ShellStream(this, ch);
    }

    // ------------------------------------------------------------------
    // Sync push
    // ------------------------------------------------------------------

    void pushFile(File file, String remotePath, Progress progress)
            throws IOException, InterruptedException {
        try (InputStream in = new FileInputStream(file)) {
            pushStream(in, file.length(), remotePath, progress);
        }
    }

    void pushBytes(byte[] data, String remotePath, Progress progress)
            throws IOException, InterruptedException {
        pushStream(new java.io.ByteArrayInputStream(data), data.length, remotePath, progress);
    }

    void pushStream(InputStream in, long total, String remotePath, Progress progress)
            throws IOException, InterruptedException {
        Channel ch = openChannel("sync:");
        SyncReader sync = new SyncReader(ch);
        boolean success = false;
        try {
            // Android 9 adbd parses the SEND payload as "path,mode" (the mode is
            // taken after the last comma); sending a bare path fails with
            // "missing , in ID_SEND". The trailing NUL is counted in the length.
            byte[] path = (remotePath + ",0644\0").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream header = new ByteArrayOutputStream(8 + path.length);
            writeAscii(header, "SEND");
            writeInt(header, path.length);
            header.write(path);
            channelWrite(ch, header.toByteArray());
            // Android 9 adbd does not acknowledge SEND before DATA: its
            // handle_send_file() opens the target and goes straight into the
            // DATA loop, replying OKAY/FAIL only after DONE. Waiting here
            // deadlocks (the file is created, but no status ever arrives).

            int chunkSize = Math.min(64 * 1024, maxPayload - 8);
            if (chunkSize < 1) {
                throw new IOException("ADB: недопустимый размер пакета maxPayload=" + maxPayload);
            }
            byte[] buffer = new byte[chunkSize];
            long done = 0;
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Отменено");
                }
                ByteArrayOutputStream msg = new ByteArrayOutputStream(8 + n);
                writeAscii(msg, "DATA");
                writeInt(msg, n);
                msg.write(buffer, 0, n);
                channelWrite(ch, msg.toByteArray());
                done += n;
                if (progress != null) {
                    progress.progress(done, total);
                }
            }
            if (done != total) {
                throw new IOException("ADB: передано " + done + " из " + total
                        + " байт — файл не отправлен");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Отменено");
            }
            ByteArrayOutputStream doneMsg = new ByteArrayOutputStream(8);
            writeAscii(doneMsg, "DONE");
            writeInt(doneMsg, 0);
            channelWrite(ch, doneMsg.toByteArray());
            sync.expectOkay();
            success = true;
        } finally {
            closeChannel(ch);
            if (!success) {
                // Best-effort cleanup is the caller's responsibility.
            }
        }
    }

    static final class SyncFailureException extends IOException {
        SyncFailureException(String message) {
            super(message);
        }
    }

    private final class SyncReader {
        private final Channel ch;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        SyncReader(Channel ch) {
            this.ch = ch;
        }

        void expectOkay() throws IOException, InterruptedException {
            byte[] header = readExact(8);
            String id = new String(header, 0, 4, StandardCharsets.US_ASCII);
            int length = getInt(header, 4);
            if ("OKAY".equals(id)) {
                if (length > 0) {
                    readExact(length);
                }
                return;
            }
            if ("FAIL".equals(id)) {
                String message = new String(readExact(Math.max(0, length)), StandardCharsets.UTF_8);
                throw new SyncFailureException("ADB sync: " + message);
            }
            throw new IOException("ADB sync: неожиданный ответ " + id);
        }

        private byte[] readExact(int count) throws IOException, InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (buffer.size() < count) {
                byte[] chunk = ch.packets.poll(250, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (ch.remoteClosed || readerError != null) {
                        throw new IOException("ADB sync: канал закрыт станцией до ответа"
                                + (readerError == null ? "" : " (" + readerError.getMessage() + ")"));
                    }
                    if (System.nanoTime() >= deadline) {
                        throw new IOException("ADB sync: тайм-аут ожидания ответа");
                    }
                    continue;
                }
                buffer.write(chunk);
            }
            byte[] all = buffer.toByteArray();
            byte[] result = new byte[count];
            System.arraycopy(all, 0, result, 0, count);
            buffer.reset();
            if (all.length > count) {
                buffer.write(all, count, all.length - count);
            }
            return result;
        }
    }

    // ------------------------------------------------------------------
    // Interactive shell stream (used by the root bridge)
    // ------------------------------------------------------------------

    static final class ShellStream implements Closeable {
        private final AdbClient client;
        private final Channel ch;
        private final Object lock = new Object();
        private final ArrayDeque<String> lines = new ArrayDeque<>();
        private final ByteArrayOutputStream partialLine = new ByteArrayOutputStream();
        private final Thread pump;
        private volatile boolean eof;
        private volatile int exitCode = -1;

        ShellStream(AdbClient client, Channel ch) {
            this.client = client;
            this.ch = ch;
            this.pump = new Thread(this::pumpLoop, "adb-shell-pump");
            this.pump.setDaemon(true);
            this.pump.start();
        }

        private void pumpLoop() {
            ShellFrames frames = new ShellFrames();
            try {
                while (!eof) {
                    byte[] chunk = ch.packets.poll(250, TimeUnit.MILLISECONDS);
                    if (chunk != null) {
                        frames.append(chunk);
                        frames.drain((id, buf, off, len) -> {
                            if (id == 1 || id == 2) {
                                // stdout and stderr are distinct streams in shell-v2; merge both
                                // so a root worker's denial/diagnostic lines reach the journal.
                                appendOutput(buf, off, len);
                            } else if (id == 3 && len >= 1) {
                                exitCode = buf[off] & 0xff;
                                synchronized (lock) {
                                    eof = true;
                                    lock.notifyAll();
                                }
                            }
                        });
                    } else if (ch.remoteClosed) {
                        synchronized (lock) {
                            eof = true;
                            lock.notifyAll();
                        }
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        private void appendOutput(byte[] data, int off, int len) {
            synchronized (lock) {
                for (int i = off; i < off + len; i++) {
                    byte b = data[i];
                    if (b == '\n') {
                        lines.add(takePartial());
                    } else {
                        partialLine.write(b);
                    }
                }
                lock.notifyAll();
            }
        }

        private String takePartial() {
            String s = new String(partialLine.toByteArray(), StandardCharsets.UTF_8);
            partialLine.reset();
            if (s.endsWith("\r")) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }

        String readLine(int timeoutMs) throws InterruptedException {
            synchronized (lock) {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (lines.isEmpty()) {
                    if (eof) {
                        if (partialLine.size() > 0) {
                            lines.add(takePartial());
                            break;
                        }
                        return null;
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return null;
                    }
                    lock.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                }
                return lines.poll();
            }
        }

        void writeLine(String line) throws IOException, InterruptedException {
            byte[] payload = (line + "\n").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream frame = new ByteArrayOutputStream(5 + payload.length);
            frame.write(0); // stdin
            writeInt(frame, payload.length);
            frame.write(payload);
            client.channelWrite(ch, frame.toByteArray());
        }

        boolean isEof() {
            synchronized (lock) {
                return eof;
            }
        }

        int exitCode() {
            return exitCode;
        }

        @Override
        public void close() {
            synchronized (lock) {
                eof = true;
                lock.notifyAll();
            }
            client.closeChannel(ch);
        }
    }

    // ------------------------------------------------------------------
    // Framing helpers
    // ------------------------------------------------------------------

    private interface FrameSink {
        void frame(int id, byte[] data, int off, int len);
    }

    private static final class ShellFrames {
        private byte[] data = new byte[16 * 1024];
        private int size;

        void append(byte[] chunk) {
            ensure(size + chunk.length);
            System.arraycopy(chunk, 0, data, size, chunk.length);
            size += chunk.length;
        }

        private void ensure(int capacity) {
            if (capacity <= data.length) {
                return;
            }
            int next = data.length;
            while (next < capacity) {
                next *= 2;
            }
            byte[] bigger = new byte[next];
            System.arraycopy(data, 0, bigger, 0, size);
            data = bigger;
        }

        void drain(FrameSink sink) {
            int off = 0;
            while (size - off >= 5) {
                int id = data[off] & 0xff;
                int length = getInt(data, off + 1);
                if (length < 0 || length > (1 << 20)) {
                    off = size; // corrupt stream, drop buffer
                    break;
                }
                if (size - off - 5 < length) {
                    break;
                }
                sink.frame(id, data, off + 5, length);
                off += 5 + length;
            }
            if (off > 0) {
                System.arraycopy(data, off, data, 0, size - off);
                size -= off;
            }
        }
    }

    boolean isAlive() {
        return !closed.get() && socket.isConnected() && !socket.isClosed() && readerError == null;
    }

    IOException readerError() {
        return readerError;
    }

    @Override
    public void close() {
        ACTIVE.remove(this);
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (Channel ch : new ArrayList<>(channels.values())) {
            ch.remoteClosed = true;
            ch.opened.countDown();
            ch.closedLatch.countDown();
        }
        channels.clear();
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    // Little-endian helpers ------------------------------------------------

    private static int getInt(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }

    private static void putInt(byte[] b, int off, int value) {
        b[off] = (byte) (value & 0xff);
        b[off + 1] = (byte) ((value >>> 8) & 0xff);
        b[off + 2] = (byte) ((value >>> 16) & 0xff);
        b[off + 3] = (byte) ((value >>> 24) & 0xff);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 24) & 0xff);
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        out.write(b, 0, b.length);
    }
}
