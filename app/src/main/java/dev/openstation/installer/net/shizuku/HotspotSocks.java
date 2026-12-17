package dev.openstation.installer.net.shizuku;

import android.net.Network;

import dev.openstation.installer.net.DnsWire;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * SOCKS5 server fed by HEV in the app process.
 *
 * <p>HEV opens SOCKS5 sessions for every flow leaving the test TUN. This server redirects
 * the station's DNS traffic (TCP and UDP port 53) to the app's local resolver and redirects
 * TCP 443/80 addressed to {@link ShizukuNetwork#TUNNEL_GATEWAY_IP} to the local Quasar
 * listeners. Every other flow is connected through the phone's physical {@link java.net.Network},
 * which is what gives the station real internet access.</p>
 *
 * <p>Ported from the reference {@code HotspotSocks}, with the reference app's event logger
 * replaced by a {@link Consumer} and with local redirects exempt from physical-network
 * binding. Package-visible: only {@link ShizukuNetwork} creates it.</p>
 */
final class HotspotSocks implements AutoCloseable {

    private static final String LOOPBACK = "127.0.0.1";
    private static final int MAX_PACKET = 65535;
    private static final int SOCKS_TIMEOUT_MS = 10000;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int STREAM_TIMEOUT_MS = 300000;
    private static final int UDP_TIMEOUT_MS = 10000;
    private static final int BUFFER_BYTES = 16384;

    private volatile boolean closed;
    private long lastError;

    private volatile Network physical;
    private final String localDnsAddress;
    private final int localDnsPort;
    private final String tunnelGatewayIp;
    private final int localHttpsPort;
    private final int localHttpPort;
    private final String user;
    private final String password;
    private final Consumer<String> log;
    private final ServerSocket server;

    private final Set<Closeable> sockets = ConcurrentHashMap.newKeySet();
    private final Map<Closeable, Network> boundNetworks = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers =
            new ThreadPoolExecutor(0, 256, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ThreadPoolExecutor pumps =
            new ThreadPoolExecutor(0, 256, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ThreadPoolExecutor datagrams =
            new ThreadPoolExecutor(8, 64, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256));
    private final AtomicLong rejectedSessions = new AtomicLong();
    private final AtomicLong rejectedUdp = new AtomicLong();

    HotspotSocks(Network physical, String localDnsAddress, int localDnsPort,
                 String tunnelGatewayIp, int localHttpsPort, int localHttpPort,
                 String user, String password, Consumer<String> log) throws IOException {
        this.physical = physical;
        this.localDnsAddress = localDnsAddress;
        this.localDnsPort = localDnsPort;
        this.tunnelGatewayIp = tunnelGatewayIp;
        this.localHttpsPort = localHttpsPort;
        this.localHttpPort = localHttpPort;
        this.user = user;
        this.password = password;
        this.log = log;
        ServerSocket socket = new ServerSocket();
        this.server = socket;
        socket.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), 0));
    }

    int port() {
        return server.getLocalPort();
    }

    void start() {
        Thread thread = new Thread(this::acceptLoop, "shizuku-socks");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(server);
        for (Closeable socket : sockets) {
            closeQuietly(socket);
        }
        sockets.clear();
        boundNetworks.clear();
        workers.shutdownNow();
        pumps.shutdownNow();
        datagrams.shutdownNow();
    }

    /**
     * Switches outbound connections to a new physical network and closes every socket still
     * bound to the old one, so HEV re-opens those flows on the new network. Called by
     * {@link ShizukuNetwork} when the phone changes its internet connection. Same contract
     * as the reference {@code HotspotSocks.updatePhysical}: a null network is an error.
     */
    synchronized void updatePhysical(Network network) throws IOException {
        if (network == null) {
            throw new IOException("Нет исходящей интернет-сети");
        }
        if (closed) {
            return;
        }
        physical = network;
        for (Map.Entry<Closeable, Network> entry : boundNetworks.entrySet()) {
            if (!network.equals(entry.getValue())) {
                closeQuietly(entry.getKey());
            }
        }
    }

    // ------------------------------------------------------------------ accept / handshake

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                sockets.add(socket);
                try {
                    workers.execute(() -> handle(socket));
                } catch (RejectedExecutionException e) {
                    rejectedSessions.incrementAndGet();
                    error(new IOException("Лимит одновременных SOCKS-соединений", e));
                    sockets.remove(socket);
                    closeQuietly(socket);
                }
            } catch (IOException e) {
                if (!closed) {
                    error(new IOException("SOCKS accept: " + e, e));
                }
                return;
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(SOCKS_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            if (octet(in) != 5) {
                throw new IOException("SOCKS version");
            }
            byte[] methods = read(in, octet(in));
            boolean authOffered = false;
            for (byte method : methods) {
                authOffered |= method == 2;
            }
            out.write(new byte[]{5, (byte) (authOffered ? 2 : 255)});
            out.flush();
            if (!authOffered) {
                error(new IOException("HEV не предложил SOCKS-аутентификацию"));
                return;
            }
            if (octet(in) != 1) {
                return;
            }

            String sentUser = new String(read(in, octet(in)), StandardCharsets.UTF_8);
            String sentPassword = new String(read(in, octet(in)), StandardCharsets.UTF_8);
            boolean authenticated = MessageDigest.isEqual(
                    sentUser.getBytes(StandardCharsets.UTF_8),
                    user.getBytes(StandardCharsets.UTF_8))
                    & MessageDigest.isEqual(
                    sentPassword.getBytes(StandardCharsets.UTF_8),
                    password.getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{1, (byte) (authenticated ? 0 : 1)});
            out.flush();
            if (!authenticated) {
                error(new IOException("SOCKS-аутентификация не прошла"));
                return;
            }

            byte[] request = read(in, 4);
            if (request[0] != 5 || request[2] != 0) {
                return;
            }
            InetAddress address = address(in, request[3] & 0xFF);
            int port = (octet(in) << 8) | octet(in);
            int command = request[1] & 0xFF;
            log.accept("SOCKS команда=" + command + " адрес=" + address.getHostAddress()
                    + ":" + port);
            if (command == 1) {
                connect(socket, in, out, address, port);
            } else if (command == 3) {
                udp(socket, in, out);
            } else {
                reply(out, 7, 0);
            }
        } catch (Exception e) {
            if (!closed && !(e instanceof EOFException)) {
                error(new IOException("SOCKS handshake: " + e, e));
            }
        } finally {
            sockets.remove(socket);
            closeQuietly(socket);
        }
    }

    // ------------------------------------------------------------------ TCP CONNECT

    private void connect(Socket client, InputStream in, OutputStream out, InetAddress address,
                         int port) throws IOException {
        boolean dns = port == 53;
        boolean local = dns;
        InetAddress connectAddress = address;
        int connectPort = port;
        if (dns) {
            connectAddress = InetAddress.getByName(localDnsAddress);
            connectPort = localDnsPort;
        } else if (port == 443 && address.getHostAddress().equals(tunnelGatewayIp)) {
            connectAddress = InetAddress.getByName(LOOPBACK);
            connectPort = localHttpsPort;
            local = true;
        } else if (port == 80 && address.getHostAddress().equals(tunnelGatewayIp)) {
            connectAddress = InetAddress.getByName(LOOPBACK);
            connectPort = localHttpPort;
            local = true;
        }

        Socket outbound = new Socket();
        sockets.add(outbound);
        try {
            if (!local) {
                Network network = physical;
                if (network != null) {
                    boundNetworks.put(outbound, network);
                    network.bindSocket(outbound);
                }
            }
            outbound.connect(new InetSocketAddress(connectAddress, connectPort),
                    CONNECT_TIMEOUT_MS);
            outbound.setSoTimeout(STREAM_TIMEOUT_MS);
            client.setSoTimeout(STREAM_TIMEOUT_MS);
            reply(out, 0, outbound.getLocalPort());
            if (dns) {
                dnsTcp(in, out, outbound);
            } else {
                Future<?> pump = pumps.submit(() -> copyTraffic(in, outbound, "TCP запрос"));
                copyTraffic(outbound.getInputStream(), client, "TCP ответ");
                pump.cancel(true);
            }
        } finally {
            boundNetworks.remove(outbound);
            sockets.remove(outbound);
            closeQuietly(outbound);
        }
    }

    private void copyTraffic(InputStream source, Socket target, String label) {
        try {
            byte[] buffer = new byte[BUFFER_BYTES];
            boolean first = true;
            while (true) {
                int read = source.read(buffer);
                if (read == -1) {
                    if (!target.isClosed()) {
                        target.shutdownOutput();
                    }
                    return;
                }
                if (read == 0) {
                    continue;
                }
                target.getOutputStream().write(buffer, 0, read);
                target.getOutputStream().flush();
                if (first) {
                    log.accept(label + " · " + read + " байт");
                    first = false;
                }
            }
        } catch (IOException e) {
            if (closed || target.isClosed()) {
                return;
            }
            error(new IOException(label + ": " + e, e));
        }
    }

    private void dnsTcp(InputStream in, OutputStream out, Socket upstream) throws IOException {
        while (!closed) {
            byte[] query;
            try {
                query = readFrame(in);
            } catch (EOFException e) {
                return;
            }
            long started = System.nanoTime();
            writeFrame(upstream.getOutputStream(), query);
            byte[] response = readFrame(upstream.getInputStream());
            validate(query, response);
            writeFrame(out, response);
            logDns(query, response, started);
        }
    }

    // ------------------------------------------------------------------ UDP ASSOCIATE

    private void udp(Socket client, InputStream in, OutputStream out) throws IOException {
        DatagramSocket relay = new DatagramSocket(
                new InetSocketAddress(InetAddress.getByName(LOOPBACK), 0));
        sockets.add(relay);
        AtomicBoolean associationClosed = new AtomicBoolean();
        try {
            reply(out, 0, relay.getLocalPort());
            client.setSoTimeout(0);
            relay.setSoTimeout(1000);
            AtomicReference<SocketAddress> clientAddress = new AtomicReference<>();
            Future<?> receiver = pumps.submit(() -> receiveUdp(relay, clientAddress, associationClosed));
            while (!closed && in.read() != -1) {
                // The client keeps the association open; traffic arrives on the datagram
                // socket above.
            }
            associationClosed.set(true);
            receiver.cancel(true);
        } finally {
            associationClosed.set(true);
            sockets.remove(relay);
            closeQuietly(relay);
        }
    }

    private void receiveUdp(DatagramSocket relay, AtomicReference<SocketAddress> clientAddress,
                            AtomicBoolean associationClosed) {
        while (!closed && !associationClosed.get() && !relay.isClosed()) {
            try {
                DatagramPacket packet = new DatagramPacket(new byte[MAX_PACKET], MAX_PACKET);
                relay.receive(packet);
                if (!packet.getAddress().isLoopbackAddress()) {
                    continue;
                }
                SocketAddress expected = clientAddress.get();
                if (expected == null) {
                    clientAddress.compareAndSet(null, packet.getSocketAddress());
                    expected = clientAddress.get();
                }
                if (!expected.equals(packet.getSocketAddress())) {
                    continue;
                }
                final SocketAddress from = expected;
                byte[] datagram = Arrays.copyOfRange(packet.getData(), packet.getOffset(),
                        packet.getOffset() + packet.getLength());
                try {
                    datagrams.execute(() -> udpExchange(relay, from, datagram));
                } catch (RejectedExecutionException e) {
                    rejectedUdp.incrementAndGet();
                    error(new IOException("Очередь UDP заполнена", e));
                }
            } catch (SocketTimeoutException e) {
                // Idle period.
            } catch (IOException e) {
                if (!closed && !associationClosed.get() && !relay.isClosed()) {
                    error(new IOException("UDP receive: " + e, e));
                }
                return;
            }
        }
    }

    private void udpExchange(DatagramSocket relay, SocketAddress client, byte[] datagram) {
        String stage = "UDP заголовок";
        DatagramSocket outbound = null;
        try {
            ByteArrayInputStream header = new ByteArrayInputStream(datagram);
            byte[] prefix = read(header, 4);
            if (prefix[0] != 0 || prefix[1] != 0 || prefix[2] != 0) {
                return; // Fragmented datagrams are not forwarded.
            }
            InetAddress address = address(header, prefix[3] & 0xFF);
            if (address.isMulticastAddress()) {
                return;
            }
            int port = (octet(header) << 8) | octet(header);
            int headerLength = datagram.length - header.available();
            stage = "UDP " + address.getHostAddress() + ":" + port;
            byte[] payload = readBounded(header, 65507);

            boolean dns = port == 53;
            InetAddress connectAddress = dns ? InetAddress.getByName(localDnsAddress) : address;
            int connectPort = dns ? localDnsPort : port;

            outbound = new DatagramSocket((SocketAddress) null);
            sockets.add(outbound);
            if (!dns) {
                Network network = physical;
                if (network != null) {
                    boundNetworks.put(outbound, network);
                    network.bindSocket(outbound);
                }
            }
            outbound.bind(new InetSocketAddress(0));
            outbound.connect(connectAddress, connectPort);
            outbound.setSoTimeout(UDP_TIMEOUT_MS);
            long started = System.nanoTime();
            outbound.send(new DatagramPacket(payload, payload.length));

            DatagramPacket response = new DatagramPacket(new byte[MAX_PACKET], MAX_PACKET);
            outbound.receive(response);
            byte[] responseBytes = Arrays.copyOfRange(response.getData(),
                    response.getOffset(),
                    response.getOffset() + response.getLength());
            if (dns) {
                validate(payload, responseBytes);
                logDns(payload, responseBytes, started);
            }

            int total = headerLength + responseBytes.length;
            byte[] replyBytes = new byte[total];
            System.arraycopy(datagram, 0, replyBytes, 0, headerLength);
            System.arraycopy(responseBytes, 0, replyBytes, headerLength, responseBytes.length);
            relay.send(new DatagramPacket(replyBytes, total, client));
        } catch (Exception e) {
            if (!closed) {
                error(new IOException(stage + ": " + e, e));
            }
        } finally {
            if (outbound != null) {
                boundNetworks.remove(outbound);
                sockets.remove(outbound);
                closeQuietly(outbound);
            }
        }
    }

    // ------------------------------------------------------------------ DNS framing / logging

    private static byte[] readFrame(InputStream input) throws IOException {
        DataInputStream data = new DataInputStream(input);
        int length = data.readUnsignedShort();
        if (length < 12) {
            throw new IOException("Короткий DNS-кадр");
        }
        byte[] frame = new byte[length];
        data.readFully(frame);
        return frame;
    }

    private static void writeFrame(OutputStream output, byte[] frame) throws IOException {
        DataOutputStream data = new DataOutputStream(output);
        data.writeShort(frame.length);
        data.write(frame);
        data.flush();
    }

    private static void validate(byte[] query, byte[] response) throws IOException {
        if (query.length < 12 || response.length < 12
                || query[0] != response[0] || query[1] != response[1]) {
            throw new IOException("DNS ID mismatch");
        }
        DnsWire.Question expected = DnsWire.question(query);
        DnsWire.Question actual = DnsWire.question(response);
        if (!expected.name.equals(actual.name) || expected.type != actual.type) {
            throw new IOException("DNS question mismatch");
        }
    }

    private void logDns(byte[] query, byte[] response, long startedNanos) {
        if (closed) {
            return;
        }
        try {
            DnsWire.Question question = DnsWire.question(query);
            long millis = (System.nanoTime() - startedNanos) / 1_000_000L;
            log.accept("DNS " + question.name + " · TYPE" + question.type + " → "
                    + localDnsAddress + ":" + localDnsPort + " · " + millis + " мс · "
                    + rcodeName(response));
        } catch (IOException e) {
            log.accept("DNS: не удалось разобрать пакет: " + e.getMessage());
        }
    }

    private static String rcodeName(byte[] response) {
        if (response.length < 4) {
            return "RCODE ?";
        }
        switch (response[3] & 0x0F) {
            case 0:
                return "NOERROR";
            case 1:
                return "FORMERR";
            case 2:
                return "SERVFAIL";
            case 3:
                return "NXDOMAIN";
            case 4:
                return "NOTIMP";
            case 5:
                return "REFUSED";
            default:
                return "RCODE " + (response[3] & 0x0F);
        }
    }

    // ------------------------------------------------------------------ wire helpers

    private static InetAddress address(InputStream input, int type) throws IOException {
        if (type == 1) {
            return InetAddress.getByAddress(read(input, 4));
        }
        if (type == 4) {
            return InetAddress.getByAddress(read(input, 16));
        }
        throw new IOException("Numeric SOCKS addresses required");
    }

    private static int octet(InputStream input) throws IOException {
        int value = input.read();
        if (value >= 0) {
            return value;
        }
        throw new EOFException();
    }

    private static byte[] read(InputStream input, int length) throws IOException {
        byte[] buffer = new byte[length];
        new DataInputStream(input).readFully(buffer);
        return buffer;
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (out.size() < limit) {
            int read = input.read(buffer, 0, Math.min(8192, limit - out.size()));
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void reply(OutputStream output, int code, int port) throws IOException {
        output.write(new byte[]{5, (byte) code, 0, 1, 127, 0, 0, 1,
                (byte) (port >> 8), (byte) port});
        output.flush();
    }

    private void error(Exception e) {
        if (closed) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - lastError < 3000) {
                return;
            }
            lastError = now;
        }
        log.accept("Shizuku SOCKS: " + e.getClass().getSimpleName() + ": " + e.getMessage());
    }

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
