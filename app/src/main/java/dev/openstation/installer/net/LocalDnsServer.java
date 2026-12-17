package dev.openstation.installer.net;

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
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small DNS server that hijacks a fixed set of names to a local IPv4 address and forwards
 * everything else to an upstream resolver.
 *
 * <p>Used on the hotspot gateway while the station is tethered to the phone: root mode installs
 * an iptables DNAT rule sending the station's DNS traffic to {@code listenIp:port}, so the server
 * can bind a non-privileged port as well as 53. Names in {@code hijackNames} (and any name below
 * them) get an A answer pointing at {@code answerIp}; AAAA and every other QTYPE get NOERROR with
 * zero answers so the station falls back to the A record. All remaining queries are forwarded
 * byte for byte over UDP to {@code upstreamDns:53}, retrying over TCP when the UDP answer is
 * truncated or the UDP exchange fails.</p>
 *
 * <p>Pure Java (no Android imports) so the server can be unit-tested on a desktop JVM. Both UDP
 * and TCP listen on the same address and port; all worker threads are daemons.</p>
 */
public final class LocalDnsServer implements AutoCloseable {

    /** Enables diagnostics on {@code System.err}; off by default. */
    public static volatile boolean DEBUG = false;

    /** Receives one call per distinct hijacked name; may be called on any thread. */
    public interface Listener {
        void onHijacked(String name, int type);
    }

    private static final int UPSTREAM_PORT = 53;
    private static final int UDP_WORKERS = 8;
    private static final int UDP_QUEUE = 64;
    private static final int UDP_MAX_RESPONSE = 512;
    private static final int UDP_BUFFER = 4096;
    private static final int TCP_BACKLOG = 16;
    private static final int MAX_TCP_CONNECTIONS = 16;
    private static final int FORWARD_TIMEOUT_MS = 4000;
    private static final int TCP_IDLE_TIMEOUT_MS = 10000;

    private final String listenIp;
    private final InetAddress listenAddress;
    private final int requestedPort;
    private final String answerIp;
    private final Set<String> hijackExact;
    private final Set<String> hijackSuffixes;
    private final InetAddress upstreamDns;
    private final Listener listener;
    private final Set<String> notifiedNames = ConcurrentHashMap.newKeySet();

    private final Object lock = new Object();
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger tcpConnectionCounter = new AtomicInteger();
    private final Semaphore tcpSlots = new Semaphore(MAX_TCP_CONNECTIONS);

    private volatile boolean running;
    private volatile int boundPort;
    private volatile DatagramSocket udpSocket;
    private volatile ServerSocket tcpSocket;
    private volatile ExecutorService udpWorkers;
    private Thread udpThread;
    private Thread tcpThread;

    /**
     * @param listenIp     address the UDP and TCP sockets bind to, as an IP literal
     *                     (e.g. the hotspot gateway, or {@code 0.0.0.0})
     * @param port         port to bind; 0 picks an ephemeral port (see {@link #port()})
     * @param answerIp     IPv4 address returned for hijacked A queries
     * @param hijackNames  names to hijack; entries also match every name below them
     * @param upstreamDns  resolver that receives all other queries, always on port 53
     */
    public LocalDnsServer(String listenIp, int port, String answerIp,
                          Set<String> hijackNames, InetAddress upstreamDns) {
        this(listenIp, port, answerIp, hijackNames, upstreamDns, null);
    }

    public LocalDnsServer(String listenIp, int port, String answerIp,
                          Set<String> hijackNames, InetAddress upstreamDns,
                          Listener listener) {
        if (listenIp == null || listenIp.trim().isEmpty()) {
            throw new IllegalArgumentException("listenIp is required");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (answerIp == null) {
            throw new IllegalArgumentException("answerIp is required");
        }
        if (upstreamDns == null) {
            throw new IllegalArgumentException("upstreamDns is required");
        }
        try {
            DnsWire.parseIpv4(answerIp);
        } catch (IOException e) {
            throw new IllegalArgumentException("answerIp is not an IPv4 literal: " + answerIp, e);
        }
        try {
            this.listenAddress = InetAddress.getByName(listenIp.trim());
        } catch (IOException e) {
            throw new IllegalArgumentException("listenIp cannot be resolved: " + listenIp, e);
        }
        this.listenIp = listenIp.trim();
        this.requestedPort = port;
        this.boundPort = port;
        this.answerIp = answerIp.trim();
        this.upstreamDns = upstreamDns;
        this.listener = listener;

        Set<String> exact = new HashSet<>();
        Set<String> suffixes = new HashSet<>();
        if (hijackNames != null) {
            for (String rawName : hijackNames) {
                if (rawName == null) {
                    continue;
                }
                String name = rawName.trim().toLowerCase(Locale.ROOT);
                while (name.endsWith(".")) {
                    name = name.substring(0, name.length() - 1);
                }
                if (name.isEmpty()) {
                    continue;
                }
                exact.add(name);
                suffixes.add("." + name);
            }
        }
        this.hijackExact = Collections.unmodifiableSet(exact);
        this.hijackSuffixes = Collections.unmodifiableSet(suffixes);
    }

    /** Clears the per-name dedupe set so local self-tests do not hide later station hits. */
    public void resetNotifications() {
        notifiedNames.clear();
    }

    /** Binds the sockets and starts the UDP and TCP threads. A no-op when already running. */
    public void start() {
        synchronized (lock) {
            if (running) {
                return;
            }
            DatagramSocket udp = null;
            ServerSocket tcp = null;
            int bindPort = requestedPort;
            try {
                udp = new DatagramSocket((SocketAddress) null);
                udp.setReuseAddress(true);
                udp.bind(new InetSocketAddress(listenAddress, bindPort));
                if (bindPort == 0) {
                    bindPort = udp.getLocalPort();
                }
                tcp = new ServerSocket();
                tcp.setReuseAddress(true);
                tcp.bind(new InetSocketAddress(listenAddress, bindPort), TCP_BACKLOG);
            } catch (IOException e) {
                closeQuietly(udp);
                closeQuietly(tcp);
                throw new IllegalStateException(
                        "cannot bind DNS server to " + listenIp + ":" + requestedPort, e);
            } catch (RuntimeException e) {
                closeQuietly(udp);
                closeQuietly(tcp);
                throw e;
            }

            udpSocket = udp;
            tcpSocket = tcp;
            boundPort = bindPort;
            udpWorkers = new ThreadPoolExecutor(UDP_WORKERS, UDP_WORKERS, 0L,
                    TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(UDP_QUEUE),
                    new WorkerFactory(), new ThreadPoolExecutor.AbortPolicy());
            running = true;

            Thread udpLoop = new Thread(this::udpLoop, "dns-udp");
            udpLoop.setDaemon(true);
            Thread tcpLoop = new Thread(this::tcpLoop, "dns-tcp");
            tcpLoop.setDaemon(true);
            udpThread = udpLoop;
            tcpThread = tcpLoop;
            udpLoop.start();
            tcpLoop.start();
        }
    }

    /** Stops both listeners and all workers. Idempotent. */
    @Override
    public void close() {
        synchronized (lock) {
            if (!running && udpSocket == null && tcpSocket == null) {
                return;
            }
            running = false;
            closeQuietly(udpSocket);
            udpSocket = null;
            closeQuietly(tcpSocket);
            tcpSocket = null;
            for (Socket connection : connections) {
                closeQuietly(connection);
            }
            connections.clear();
            ExecutorService workers = udpWorkers;
            udpWorkers = null;
            if (workers != null) {
                workers.shutdownNow();
            }
            if (udpThread != null) {
                udpThread.interrupt();
                udpThread = null;
            }
            if (tcpThread != null) {
                tcpThread.interrupt();
                tcpThread = null;
            }
        }
    }

    /** True between a successful {@link #start()} and {@link #close()}. */
    public boolean isRunning() {
        return running;
    }

    /** Actual bound port; differs from the requested one only when the server was built with 0. */
    public int port() {
        return boundPort;
    }

    private void udpLoop() {
        byte[] buffer = new byte[UDP_BUFFER];
        while (running) {
            DatagramSocket socket = udpSocket;
            if (socket == null) {
                break;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (IOException e) {
                if (!running || socket.isClosed()) {
                    break;
                }
                debug("udp receive failed: " + e);
                continue;
            }
            byte[] query = new byte[packet.getLength()];
            System.arraycopy(packet.getData(), packet.getOffset(), query, 0, query.length);
            InetAddress clientAddress = packet.getAddress();
            int clientPort = packet.getPort();
            ExecutorService workers = udpWorkers;
            if (workers == null) {
                break;
            }
            try {
                workers.execute(() -> handleUdp(query, clientAddress, clientPort));
            } catch (RejectedExecutionException e) {
                debug("udp worker pool rejected a packet: " + e.getMessage());
            }
        }
    }

    private void handleUdp(byte[] query, InetAddress address, int port) {
        byte[] response = handle(query, false);
        if (response == null) {
            return;
        }
        if (response.length > UDP_MAX_RESPONSE) {
            response = DnsWire.truncate(response, UDP_MAX_RESPONSE);
        }
        DatagramSocket socket = udpSocket;
        if (socket == null || socket.isClosed()) {
            return;
        }
        try {
            socket.send(new DatagramPacket(response, response.length, address, port));
        } catch (IOException e) {
            debug("udp send to " + address.getHostAddress() + ":" + port + " failed: " + e);
        }
    }

    private void tcpLoop() {
        while (running) {
            ServerSocket server = tcpSocket;
            if (server == null) {
                break;
            }
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (!running) {
                    break;
                }
                debug("tcp accept failed: " + e);
                sleepQuietly(100);
                continue;
            }
            try {
                client.setSoTimeout(TCP_IDLE_TIMEOUT_MS);
                client.setTcpNoDelay(true);
            } catch (SocketException e) {
                debug("cannot configure tcp client: " + e);
                closeQuietly(client);
                continue;
            }
            if (!tcpSlots.tryAcquire()) {
                debug("tcp connection limit reached, dropping client");
                closeQuietly(client);
                continue;
            }
            connections.add(client);
            int number = tcpConnectionCounter.incrementAndGet();
            Thread thread;
            try {
                thread = new Thread(() -> {
                    try {
                        serveTcp(client);
                    } finally {
                        tcpSlots.release();
                    }
                }, "dns-tcp-" + number);
                thread.setDaemon(true);
                thread.start();
            } catch (RuntimeException e) {
                debug("cannot start tcp worker: " + e);
                connections.remove(client);
                closeQuietly(client);
                tcpSlots.release();
            }
        }
    }

    private void serveTcp(Socket client) {
        try {
            DataInputStream in = new DataInputStream(client.getInputStream());
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            while (running) {
                int length;
                try {
                    length = in.readUnsignedShort();
                } catch (EOFException e) {
                    break;
                }
                if (length < 12) {
                    // Zero or short frames cannot be a DNS query; answer FORMERR when
                    // possible and close instead of leaving the client waiting.
                    debug("tcp client sent a short frame (" + length + " bytes)");
                    if (length >= 2) {
                        byte[] shortQuery = new byte[length];
                        in.readFully(shortQuery);
                        byte[] error = DnsWire.formerr(shortQuery);
                        out.writeShort(error.length);
                        out.write(error);
                        out.flush();
                    }
                    break;
                }
                byte[] query = new byte[length];
                in.readFully(query);
                byte[] response = handle(query, true);
                if (response == null) {
                    break;
                }
                if (response.length > 0xFFFF) {
                    response = DnsWire.servfail(query);
                }
                out.writeShort(response.length);
                out.write(response);
                out.flush();
            }
        } catch (SocketTimeoutException e) {
            debug("tcp client " + client.getRemoteSocketAddress() + " timed out");
        } catch (IOException e) {
            debug("tcp client " + client.getRemoteSocketAddress() + " failed: " + e);
        } finally {
            connections.remove(client);
            closeQuietly(client);
        }
    }

    /** Dispatches one query: local answer for hijacked names, upstream forward otherwise. */
    private byte[] handle(byte[] query, boolean tcpClient) {
        if (query == null || query.length < 2) {
            debug("dropping packet shorter than a transaction id");
            return null;
        }
        if (DnsWire.isResponse(query)) {
            debug("dropping packet with QR=1");
            return null;
        }
        if (query.length < 12) {
            debug("malformed query: shorter than a DNS header");
            return DnsWire.formerr(query);
        }
        DnsWire.Question question;
        try {
            question = DnsWire.question(query);
        } catch (IOException e) {
            debug("malformed query: " + e.getMessage());
            return DnsWire.formerr(query);
        }
        boolean standardQuery = (query[2] & 0x78) == 0;
        if (standardQuery && isHijacked(question.name)) {
            notifyHijacked(question);
            try {
                if (question.type == DnsWire.TYPE_A) {
                    return DnsWire.answerA(query, answerIp);
                }
                // AAAA and every other type: NOERROR with zero answers, so the client falls
                // back to the A record instead of waiting on a timeout.
                return DnsWire.answerEmpty(query, DnsWire.RCODE_NOERROR);
            } catch (IOException e) {
                debug("cannot build local answer for " + question.name + ": " + e.getMessage());
                return DnsWire.servfail(query);
            }
        }
        byte[] response = forward(query, tcpClient);
        if (response == null) {
            debug("upstream " + upstreamDns.getHostAddress() + " failed for " + question.name);
            return DnsWire.servfail(query);
        }
        return response;
    }

    /** Tells the listener once per distinct name/type pair, so retries do not flood the log. */
    private void notifyHijacked(DnsWire.Question question) {
        Listener target = listener;
        if (target == null) {
            return;
        }
        String key = question.name.toLowerCase(Locale.ROOT) + "#" + question.type;
        if (notifiedNames.size() >= 500 || !notifiedNames.add(key)) {
            return;
        }
        try {
            target.onHijacked(question.name, question.type);
        } catch (RuntimeException e) {
            debug("listener failed: " + e);
        }
    }

    private boolean isHijacked(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (hijackExact.contains(normalized)) {
            return true;
        }
        for (String suffix : hijackSuffixes) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private byte[] forward(byte[] query, boolean tcpClient) {
        byte[] udpResponse = forwardUdp(query);
        if (udpResponse != null && !isTruncated(udpResponse)) {
            return udpResponse;
        }
        if (udpResponse == null) {
            debug("upstream udp failed, retrying over tcp");
        } else {
            debug("upstream udp answer is truncated, retrying over tcp");
        }
        byte[] tcpResponse = forwardTcp(query);
        if (tcpResponse != null) {
            return tcpResponse;
        }
        // A UDP client that got a TC=1 answer can retry over TCP itself; for a TCP client
        // the TCP fallback failure is terminal (SERVFAIL), not a truncated reply over TCP.
        if (!tcpClient && udpResponse != null) {
            return udpResponse;
        }
        return null;
    }

    /** Validates a response against the query: QR, ID, question name/type/class must match. */
    private static boolean matchesQuery(byte[] query, byte[] response) {
        if (response == null || response.length < 12 || !DnsWire.isResponse(response)) {
            return false;
        }
        if (DnsWire.id(response) != DnsWire.id(query)) {
            return false;
        }
        try {
            DnsWire.Question q = DnsWire.question(query);
            DnsWire.Question r = DnsWire.question(response);
            return q.type == r.type && q.qclass == r.qclass
                    && q.name.equalsIgnoreCase(r.name);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isTruncated(byte[] message) {
        return message.length >= 4 && (message[2] & 0x02) != 0;
    }

    private byte[] forwardUdp(byte[] query) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.connect(upstreamDns, UPSTREAM_PORT);
            socket.send(new DatagramPacket(query, query.length));
            long deadline = System.nanoTime() + FORWARD_TIMEOUT_MS * 1_000_000L;
            byte[] buffer = new byte[65535];
            while (true) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    debug("upstream udp timed out after " + FORWARD_TIMEOUT_MS + " ms");
                    return null;
                }
                int remainingMillis = (int) Math.max(1L, remainingNanos / 1_000_000L);
                socket.setSoTimeout(remainingMillis);
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                if (packet.getLength() < 12) {
                    continue;
                }
                byte[] response = new byte[packet.getLength()];
                System.arraycopy(packet.getData(), packet.getOffset(), response, 0, response.length);
                if (matchesQuery(query, response)) {
                    return response;
                }
                debug("upstream udp ignored a mismatched response");
            }
        } catch (IOException e) {
            debug("upstream udp " + upstreamDns.getHostAddress() + " failed: " + e);
            return null;
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    private byte[] forwardTcp(byte[] query) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(upstreamDns, UPSTREAM_PORT), FORWARD_TIMEOUT_MS);
            socket.setSoTimeout(FORWARD_TIMEOUT_MS);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = in.readUnsignedShort();
            if (length < 12) {
                debug("upstream tcp returned a " + length + "-byte answer");
                return null;
            }
            byte[] response = new byte[length];
            in.readFully(response);
            if (!matchesQuery(query, response)) {
                debug("upstream tcp answer does not match the query");
                return null;
            }
            return response;
        } catch (IOException e) {
            debug("upstream tcp " + upstreamDns.getHostAddress() + " failed: " + e);
            return null;
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing a socket whose connect failed.
            }
        }
    }

    private static void debug(String message) {
        if (DEBUG) {
            System.err.println("[dns] " + message);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    /** Names the UDP worker threads "dns-udp-N" and makes them daemons. */
    private static final class WorkerFactory implements ThreadFactory {
        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "dns-udp-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
