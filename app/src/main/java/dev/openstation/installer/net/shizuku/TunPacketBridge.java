package dev.openstation.installer.net.shizuku;

import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Pumps raw IP packets between the test-network TUN descriptor owned by the app and one end
 * of an {@code AF_UNIX}/{@code SOCK_DGRAM} socketpair handed to HEV.
 *
 * <p>HEV's native engine reads and writes L3 datagrams on its end; the two pump threads move
 * them across the socketpair. Ported from the reference {@code TunPacketBridge}; the reference
 * app's event logger is replaced by a {@link Consumer} and packet logging is bounded so a
 * busy tunnel cannot flood the UI.</p>
 */
final class TunPacketBridge implements AutoCloseable {

    private static final int MAX_PACKET = 65535;
    private static final int POLL_TIMEOUT_MS = 1000;
    private static final long BACKPRESSURE_LIMIT_MS = 5000L;
    private static final long LOG_FIRST_PACKETS = 10L;
    private static final long LOG_EVERY_PACKETS = 1000L;

    private volatile boolean closed;
    private volatile String failure = "";

    private final ParcelFileDescriptor tun;
    private final ParcelFileDescriptor engine;
    private final ParcelFileDescriptor relay;
    private final Consumer<String> log;

    private final AtomicLong outbound = new AtomicLong();
    private final AtomicLong inbound = new AtomicLong();
    private final AtomicLong outboundBytes = new AtomicLong();
    private final AtomicLong inboundBytes = new AtomicLong();

    TunPacketBridge(ParcelFileDescriptor tun, Consumer<String> log) throws Exception {
        this.tun = tun;
        this.log = log;
        FileDescriptor first = new FileDescriptor();
        FileDescriptor second = new FileDescriptor();
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, first, second);
        try {
            this.engine = ParcelFileDescriptor.dup(first);
            this.relay = ParcelFileDescriptor.dup(second);
        } finally {
            Os.close(first);
            Os.close(second);
        }
    }

    void start() {
        Thread toEngine = new Thread(
                () -> pump(tun.getFileDescriptor(), relay.getFileDescriptor(), true),
                "tun-client-to-engine");
        toEngine.setDaemon(true);
        Thread toClient = new Thread(
                () -> pump(relay.getFileDescriptor(), tun.getFileDescriptor(), false),
                "tun-engine-to-client");
        toClient.setDaemon(true);
        toEngine.start();
        toClient.start();
    }

    int fd() {
        return engine.getFd();
    }

    String error() {
        return failure;
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(relay);
        closeQuietly(engine);
    }

    // ------------------------------------------------------------------ pump

    private void pump(FileDescriptor source, FileDescriptor sink, boolean outboundDirection) {
        byte[] buffer = new byte[MAX_PACKET];
        try {
            while (!closed) {
                StructPollfd pollfd = new StructPollfd();
                pollfd.fd = source;
                pollfd.events = (short) OsConstants.POLLIN;
                if (Os.poll(new StructPollfd[]{pollfd}, POLL_TIMEOUT_MS) == 0) {
                    continue;
                }
                if (closed) {
                    break;
                }
                int length;
                try {
                    length = Os.read(source, buffer, 0, buffer.length);
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                        continue;
                    }
                    throw e;
                }
                if (length <= 0) {
                    if (!closed) {
                        throw new IOException("TUN packet channel closed");
                    }
                    break;
                }
                writePacket(sink, buffer, length);

                long packets = (outboundDirection ? outbound : inbound).incrementAndGet();
                (outboundDirection ? outboundBytes : inboundBytes).addAndGet(length);
                if (packets <= LOG_FIRST_PACKETS
                        || packets % LOG_EVERY_PACKETS == 0) {
                    log.accept((outboundDirection
                            ? "TUN клиент → движок · "
                            : "TUN движок → клиент · ")
                            + describe(buffer, length) + " #" + packets);
                }
            }
        } catch (Exception e) {
            if (closed) {
                return;
            }
            failure = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.accept("TUN остановился: " + failure);
        }
    }

    private void writePacket(FileDescriptor sink, byte[] buffer, int length) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + BACKPRESSURE_LIMIT_MS;
        while (true) {
            try {
                if (Os.write(sink, buffer, 0, length) != length) {
                    throw new IOException("Incomplete TUN datagram");
                }
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) {
                    throw e;
                }
                if (closed) {
                    return;
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw new IOException("TUN backpressure exceeded 5 seconds");
                }
                StructPollfd pollfd = new StructPollfd();
                pollfd.fd = sink;
                pollfd.events = (short) OsConstants.POLLOUT;
                Os.poll(new StructPollfd[]{pollfd}, 100);
            }
        }
    }

    // ------------------------------------------------------------------ diagnostics

    /** {outbound packets, inbound packets, outbound bytes, inbound bytes} since start. */
    long[] stats() {
        return new long[]{outbound.get(), inbound.get(), outboundBytes.get(),
                inboundBytes.get()};
    }

    static String describe(byte[] data, int length) {
        if (length >= 20 && (data[0] & 0xF0) == 0x40) {
            int protocol = data[9] & 0xFF;
            String source = ipv4(data, 12);
            String destination = ipv4(data, 16);
            int headerLength = (data[0] & 0x0F) * 4;
            StringBuilder text = new StringBuilder(96);
            text.append("IPv4 proto=").append(protocol).append(' ').append(source);
            if ((protocol == 6 || protocol == 17) && headerLength >= 20
                    && length >= headerLength + 4) {
                int sourcePort = ((data[headerLength] & 0xFF) << 8)
                        | (data[headerLength + 1] & 0xFF);
                int destinationPort = ((data[headerLength + 2] & 0xFF) << 8)
                        | (data[headerLength + 3] & 0xFF);
                text.append(':').append(sourcePort)
                        .append(" → ").append(destination)
                        .append(':').append(destinationPort);
            } else {
                text.append(" → ").append(destination);
            }
            text.append(" · ").append(length).append(" байт");
            return text.toString();
        }
        if (length >= 40 && (data[0] & 0xF0) == 0x60) {
            return "IPv6 · " + length + " байт";
        }
        return length + " байт";
    }

    private static String ipv4(byte[] data, int offset) {
        return (data[offset] & 0xFF) + "." + (data[offset + 1] & 0xFF) + "."
                + (data[offset + 2] & 0xFF) + "." + (data[offset + 3] & 0xFF);
    }

    private static void closeQuietly(ParcelFileDescriptor descriptor) {
        if (descriptor == null) {
            return;
        }
        try {
            descriptor.close();
        } catch (IOException ignored) {
            // Best effort during shutdown.
        }
    }
}
