package dev.openstation.installer.net.shizuku;

import dev.openstation.installer.net.DnsWire;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Small DNS forwarder for the Shizuku tunnel.
 *
 * <p>Listens on a loopback address and port (by default
 * {@code 127.0.0.1:5354}) and forwards every query to an upstream resolver, alternating UDP
 * and TCP on failure or truncation. It is the fallback/standalone DNS endpoint for the
 * tunnel: the normal Shizuku flow redirects port 53 to the app's {@code LocalDnsServer},
 * which additionally hijacks the Quasar names. Only one of the two may bind the port.</p>
 *
 * <p>Ported from the reference {@code DnsProxy}, minus the reference app's
 * {@code LocalNetwork} client filter (listeners bind loopback only) and its event logger.
 * Package-visible: {@link ShizukuNetwork} may expose it to the orchestrator later.</p>
 */
final class DnsProxy implements AutoCloseable {

    private static final int UPSTREAM_PORT = 53;
    private static final int UDP_BUFFER = 4096;
    private static final int UDP_TIMEOUT_MS = 2500;
    private static final int TCP_TIMEOUT_MS = 4000;
    private static final int TCP_IDLE_TIMEOUT_MS = 10000;

    private final InetAddress listenAddress;
    private final int requestedPort;
    private final InetAddress upstream;
    private final Consumer<String> log;

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 16, 30,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.AbortPolicy());

    private volatile boolean running;
    private volatile int boundPort;
    private volatile DatagramSocket udp;
    private volatile ServerSocket tcp;

    DnsProxy(InetAddress listenAddress, int port, InetAddress upstream,
             Consumer<String> log) throws IOException {
        this.listenAddress = listenAddress;
        this.requestedPort = port;
        this.upstream = upstream;
        this.log = log;
    }

    /** Binds the sockets and starts the UDP/TCP loops. A no-op when already running. */
    void start() {
        synchronized (this) {
            if (running) {
                return;
            }
            DatagramSocket udpSocket = null;
            ServerSocket tcpSocket = null;
            try {
                udpSocket = new DatagramSocket((SocketAddress) null);
                udpSocket.setReuseAddress(true);
                udpSocket.bind(new InetSocketAddress(listenAddress, requestedPort));
                int port = udpSocket.getLocalPort();
                tcpSocket = new ServerSocket();
                tcpSocket.setReuseAddress(true);
                tcpSocket.bind(new InetSocketAddress(listenAddress, port), 16);
                this.udp = udpSocket;
                this.tcp = tcpSocket;
                this.boundPort = port;
                this.running = true;
            } catch (IOException e) {
                closeQuietly(udpSocket);
                closeQuietly(tcpSocket);
                throw new IllegalStateException("Не удалось занять DNS-порт "
                        + listenAddress.getHostAddress() + ":" + requestedPort, e);
            }
        }
        Thread udpThread = new Thread(this::udpLoop, "dns-proxy-udp");
        udpThread.setDaemon(true);
        Thread tcpThread = new Thread(this::tcpLoop, "dns-proxy-tcp");
        tcpThread.setDaemon(true);
        udpThread.start();
        tcpThread.start();
    }

    /** Actual bound port; differs from the requested one only for an ephemeral request. */
    int port() {
        return boundPort;
    }

    boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        closeQuietly(udp);
        udp = null;
        closeQuietly(tcp);
        tcp = null;
        workers.shutdownNow();
    }

    // ------------------------------------------------------------------ listeners

    private void udpLoop() {
        byte[] buffer = new byte[UDP_BUFFER];
        while (running) {
            DatagramSocket socket = udp;
            if (socket == null) {
                return;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (IOException e) {
                if (!running) {
                    return;
                }
                log.accept("DNS UDP: " + e.getMessage());
                continue;
            }
            byte[] query = new byte[packet.getLength()];
            System.arraycopy(packet.getData(), packet.getOffset(), query, 0, query.length);
            InetAddress clientAddress = packet.getAddress();
            int clientPort = packet.getPort();
            try {
                workers.execute(() -> {
                    byte[] answer = exchange(query, false);
                    DatagramSocket current = udp;
                    if (current == null || current.isClosed()) {
                        return;
                    }
                    try {
                        current.send(new DatagramPacket(answer, answer.length,
                                clientAddress, clientPort));
                    } catch (IOException e) {
                        log.accept("DNS UDP send: " + e.getMessage());
                    }
                });
            } catch (RejectedExecutionException e) {
                log.accept("DNS: очередь UDP заполнена");
            }
        }
    }

    private void tcpLoop() {
        while (running) {
            ServerSocket server = tcp;
            if (server == null) {
                return;
            }
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (!running) {
                    return;
                }
                log.accept("DNS TCP accept: " + e.getMessage());
                continue;
            }
            try {
                workers.execute(() -> serveTcp(client));
            } catch (RejectedExecutionException e) {
                closeQuietly(client);
                log.accept("DNS: очередь TCP заполнена");
            }
        }
    }

    private void serveTcp(Socket client) {
        try {
            client.setSoTimeout(TCP_IDLE_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(client.getInputStream());
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            while (running) {
                int length;
                try {
                    length = in.readUnsignedShort();
                } catch (EOFException e) {
                    return;
                }
                if (length < 12 || length > 0xFFFF) {
                    return;
                }
                byte[] query = new byte[length];
                in.readFully(query);
                byte[] answer = exchange(query, true);
                out.writeShort(answer.length);
                out.write(answer);
                out.flush();
            }
        } catch (IOException e) {
            if (running) {
                log.accept("DNS TCP: " + e.getMessage());
            }
        } finally {
            closeQuietly(client);
        }
    }

    // ------------------------------------------------------------------ exchange

    private byte[] exchange(byte[] query, boolean forceTcp) {
        if (query.length < 12 || DnsWire.isResponse(query)) {
            return DnsWire.servfail(query);
        }
        DnsWire.Question question;
        try {
            question = DnsWire.question(query);
        } catch (IOException e) {
            log.accept("DNS: некорректный запрос: " + e.getMessage());
            return DnsWire.servfail(query);
        }

        long started = System.nanoTime();
        byte[] response = null;
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean useTcp = forceTcp || attempt == 1;
            try {
                byte[] candidate = useTcp ? upstreamTcp(query) : upstreamUdp(query);
                validate(query, candidate, question);
                if (!useTcp && isTruncated(candidate)) {
                    throw new IOException("Ответ усечён; повторяем по TCP");
                }
                response = candidate;
                failure = null;
                break;
            } catch (IOException e) {
                failure = e;
            }
        }

        if (response == null) {
            String reason = failure == null ? "нет ответа" : failure.getMessage();
            log.accept("DNS " + question.name + " · TYPE" + question.type + " · SERVFAIL · "
                    + reason);
            return DnsWire.servfail(query);
        }
        long millis = (System.nanoTime() - started) / 1_000_000L;
        log.accept("DNS " + question.name + " · TYPE" + question.type + " → "
                + upstream.getHostAddress() + ":" + UPSTREAM_PORT + " · " + millis + " мс");
        return response;
    }

    private static void validate(byte[] query, byte[] response, DnsWire.Question expected)
            throws IOException {
        if (response.length < 12 || !DnsWire.isResponse(response)
                || DnsWire.id(response) != DnsWire.id(query)) {
            throw new IOException("DNS ID mismatch");
        }
        DnsWire.Question actual;
        try {
            actual = DnsWire.question(response);
        } catch (IOException e) {
            throw new IOException("Ответ без вопроса", e);
        }
        if (!expected.name.equals(actual.name) || expected.type != actual.type) {
            throw new IOException("DNS question mismatch");
        }
    }

    private static boolean isTruncated(byte[] response) {
        return response.length >= 4 && (response[2] & 0x02) != 0;
    }

    private byte[] upstreamUdp(byte[] query) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        try {
            socket.connect(upstream, UPSTREAM_PORT);
            socket.setSoTimeout(UDP_TIMEOUT_MS);
            socket.send(new DatagramPacket(query, query.length));
            DatagramPacket response = new DatagramPacket(new byte[65535], 65535);
            socket.receive(response);
            byte[] answer = new byte[response.getLength()];
            System.arraycopy(response.getData(), response.getOffset(), answer, 0,
                    answer.length);
            return answer;
        } finally {
            closeQuietly(socket);
        }
    }

    private byte[] upstreamTcp(byte[] query) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(upstream, UPSTREAM_PORT), TCP_TIMEOUT_MS);
            socket.setSoTimeout(TCP_TIMEOUT_MS);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = in.readUnsignedShort();
            if (length < 12) {
                throw new IOException("Короткий DNS-ответ по TCP");
            }
            byte[] answer = new byte[length];
            in.readFully(answer);
            return answer;
        } finally {
            closeQuietly(socket);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best effort during shutdown.
        }
    }
}
