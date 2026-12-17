package dev.openstation.installer.net;

import android.content.Context;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Root-mode iptables setup for the hotspot (lane E).
 *
 * <p>{@link #apply(String, String, int, int, int)} installs:</p>
 * <ul>
 *   <li>{@code OPENSTATION_NAT} (nat/PREROUTING): DNAT from AP clients ({@code -i <apIface>})
 *       of UDP+TCP 53 to {@code gatewayIp:dnsPort}, TCP 80 to {@code gatewayIp:httpPort} and
 *       TCP 443 to {@code gatewayIp:httpsPort};</li>
 *   <li>{@code OPENSTATION_IN} (filter/INPUT): ACCEPT of those local ports, so the DNAT'ed
 *       packets reach the local DNS/Quasar servers;</li>
 *   <li>FORWARD ACCEPT rules in both directions for {@code apIface};</li>
 *   <li>{@code OPENSTATION_V6} (ip6tables INPUT+FORWARD): REJECT IPv6 DNS (UDP/TCP 53) from
 *       AP clients, mirroring AliceBridge's {@code ipv6DnsGuard};</li>
 *   <li>IPv4 forwarding via {@code /proc/sys/net/ipv4/ip_forward}.</li>
 * </ul>
 *
 * <p>{@code apply} is synchronous: it blocks until one {@code su -c} script has run all
 * iptables commands. It validates every argument and is idempotent (previous instances of
 * its own chains/rules are removed first). {@code revert} removes exactly the rules this
 * class added and never touches foreign chains; it is best effort and never throws.</p>
 */
public final class RootNetSetup {

    private static final String NAT_CHAIN = "OPENSTATION_NAT";
    private static final String INPUT_CHAIN = "OPENSTATION_IN";
    private static final String IPV6_CHAIN = "OPENSTATION_V6";

    private static final int COMMAND_TIMEOUT_SECONDS = 30;

    /** Linux IFNAMSIZ limit (15 characters), same validation as AliceBridge. */
    private static final Pattern IFACE_PATTERN =
            Pattern.compile("[a-zA-Z0-9_.-]{1,15}");

    private volatile String appliedIface;

    public RootNetSetup(Context ctx) {
        if (ctx == null) {
            throw new IllegalArgumentException("ctx is required");
        }
    }

    /**
     * Installs the DNAT, forwarding and IPv6 DNS-guard rules for {@code apIface}.
     *
     * @param apIface   tethered Wi-Fi interface name (for example {@code wlan0})
     * @param gatewayIp IPv4 address of the hotspot gateway (for example {@code 192.168.43.1})
     * @param dnsPort   local port receiving the redirected DNS traffic
     * @param httpPort  local port receiving the redirected HTTP traffic
     * @param httpsPort local port receiving the redirected HTTPS traffic
     * @throws IllegalArgumentException for an invalid interface name, address or port
     * @throws IOException              when root is unavailable or the iptables commands fail;
     *                                  partially installed rules are reverted first
     */
    public void apply(String apIface, String gatewayIp, int dnsPort, int httpPort, int httpsPort)
            throws Exception {
        String iface = requireIface(apIface);
        String gateway = canonicalIpv4(gatewayIp);
        int dns = requirePort("dnsPort", dnsPort);
        int http = requirePort("httpPort", httpPort);
        int https = requirePort("httpsPort", httpsPort);

        String previousIface = appliedIface;
        appliedIface = iface;

        RootShell.Result result = RootShell.run(
                buildApplyScript(iface, previousIface, gateway, dns, http, https),
                COMMAND_TIMEOUT_SECONDS);
        if (result.code != 0) {
            revert();
            throw new IOException("iptables apply failed (exit " + result.code + "): "
                    + detail(result));
        }
    }

    /** Removes exactly the chains, jumps and FORWARD rules this class added. Never throws. */
    public void revert() {
        try {
            RootShell.run(buildRevertScript(appliedIface), COMMAND_TIMEOUT_SECONDS);
        } catch (Exception ignored) {
            // Best effort by contract.
        }
    }

    // ------------------------------------------------------------------------------------
    // Script construction
    // ------------------------------------------------------------------------------------

    private static String buildApplyScript(String iface, String previousIface, String gateway,
            int dnsPort, int httpPort, int httpsPort) {
        StringBuilder script = new StringBuilder();
        script.append("set -e\n");
        script.append("command -v iptables >/dev/null\n");

        appendCleanup(script, iface);
        if (previousIface != null && !previousIface.equals(iface)) {
            appendForwardDeletes(script, previousIface);
        }

        String quotedIface = RootShell.quote(iface);
        String quotedGateway = RootShell.quote(gateway);

        script.append("iptables -w 5 -t nat -N ").append(NAT_CHAIN).append('\n');
        // DNS: destination-agnostic; every client query must reach the local resolver.
        appendDnatRule(script, quotedIface, gateway, false, "udp", 53, dnsPort);
        appendDnatRule(script, quotedIface, gateway, false, "tcp", 53, dnsPort);
        // HTTP/HTTPS: redirect only traffic already addressed to the hotspot gateway (the
        // address our DNS hijack returns). All other destinations pass through untouched,
        // so normal station internet (CDNs, uniproxy, video) keeps working.
        appendDnatRule(script, quotedIface, gateway, true, "tcp", 80, httpPort);
        appendDnatRule(script, quotedIface, gateway, true, "tcp", 443, httpsPort);
        script.append("iptables -w 5 -t nat -I PREROUTING 1 -j ")
                .append(NAT_CHAIN).append('\n');

        script.append("iptables -w 5 -N ").append(INPUT_CHAIN).append('\n');
        appendAcceptRule(script, quotedIface, quotedGateway, "udp", dnsPort);
        appendAcceptRule(script, quotedIface, quotedGateway, "tcp", dnsPort);
        appendAcceptRule(script, quotedIface, quotedGateway, "tcp", httpPort);
        appendAcceptRule(script, quotedIface, quotedGateway, "tcp", httpsPort);
        script.append("iptables -w 5 -I INPUT 1 -j ").append(INPUT_CHAIN).append('\n');

        script.append("iptables -w 5 -I FORWARD 1 -i ").append(quotedIface)
                .append(" -j ACCEPT\n");
        script.append("iptables -w 5 -I FORWARD 1 -o ").append(quotedIface)
                .append(" -j ACCEPT\n");

        // IPv6 DNS guard (AliceBridge ipv6DnsGuard): clients must not bypass the local DNS
        // over IPv6; skip silently on devices without ip6tables.
        script.append("if command -v ip6tables >/dev/null; then\n");
        script.append("ip6tables -w 5 -N ").append(IPV6_CHAIN).append('\n');
        script.append("ip6tables -w 5 -A ").append(IPV6_CHAIN)
                .append(" -i ").append(quotedIface)
                .append(" -p udp --dport 53 -j REJECT\n");
        script.append("ip6tables -w 5 -A ").append(IPV6_CHAIN)
                .append(" -i ").append(quotedIface)
                .append(" -p tcp --dport 53 -j REJECT\n");
        script.append("ip6tables -w 5 -I INPUT 1 -j ").append(IPV6_CHAIN).append('\n');
        script.append("ip6tables -w 5 -I FORWARD 1 -j ").append(IPV6_CHAIN).append('\n');
        script.append("fi\n");

        script.append("echo 1 > /proc/sys/net/ipv4/ip_forward\n");
        return script.toString();
    }

    private static String buildRevertScript(String iface) {
        StringBuilder script = new StringBuilder();
        script.append("command -v iptables >/dev/null 2>&1 || exit 0\n");
        appendCleanup(script, iface);
        script.append("exit 0\n");
        return script.toString();
    }

    /**
     * Removes this class's own chains and jumps. Chains are only flushed after an existence
     * check, so no foreign chain is ever touched.
     */
    private static void appendCleanup(StringBuilder script, String iface) {
        script.append("if iptables -w 5 -t nat -S ").append(NAT_CHAIN)
                .append(" >/dev/null 2>&1; then\n");
        appendDeleteJumpLoop(script, "iptables -w 5 -t nat", "PREROUTING", NAT_CHAIN);
        script.append("iptables -w 5 -t nat -F ").append(NAT_CHAIN).append('\n');
        script.append("iptables -w 5 -t nat -X ").append(NAT_CHAIN).append('\n');
        script.append("fi\n");

        script.append("if iptables -w 5 -S ").append(INPUT_CHAIN)
                .append(" >/dev/null 2>&1; then\n");
        appendDeleteJumpLoop(script, "iptables -w 5", "INPUT", INPUT_CHAIN);
        script.append("iptables -w 5 -F ").append(INPUT_CHAIN).append('\n');
        script.append("iptables -w 5 -X ").append(INPUT_CHAIN).append('\n');
        script.append("fi\n");

        appendForwardDeletes(script, iface);

        script.append("if command -v ip6tables >/dev/null 2>&1 && ip6tables -w 5 -S ")
                .append(IPV6_CHAIN).append(" >/dev/null 2>&1; then\n");
        script.append("for chain in INPUT FORWARD; do\n");
        script.append("i=0; while [ $i -lt 16 ] && ip6tables -w 5 -C $chain -j ")
                .append(IPV6_CHAIN).append(" 2>/dev/null; do ip6tables -w 5 -D $chain -j ")
                .append(IPV6_CHAIN).append(" 2>/dev/null || break; i=$((i+1)); done\n");
        script.append("done\n");
        script.append("ip6tables -w 5 -F ").append(IPV6_CHAIN).append('\n');
        script.append("ip6tables -w 5 -X ").append(IPV6_CHAIN).append('\n');
        script.append("fi\n");
    }

    private static void appendDeleteJumpLoop(StringBuilder script, String iptables,
            String parentChain, String chain) {
        // Bounded: iptables -D fails once no matching rule is left, but a misbehaving
        // implementation that always succeeds must not spin forever.
        script.append("i=0; while [ $i -lt 16 ] && ").append(iptables).append(" -C ")
                .append(parentChain).append(" -j ").append(chain).append(" 2>/dev/null; do ")
                .append(iptables).append(" -D ").append(parentChain).append(" -j ").append(chain)
                .append(" 2>/dev/null || break; i=$((i+1)); done\n");
    }

    private static void appendForwardDeletes(StringBuilder script, String iface) {
        if (iface == null) {
            return;
        }
        String quotedIface = RootShell.quote(iface);
        script.append("iptables -w 5 -D FORWARD -i ").append(quotedIface)
                .append(" -j ACCEPT 2>/dev/null || true\n");
        script.append("iptables -w 5 -D FORWARD -o ").append(quotedIface)
                .append(" -j ACCEPT 2>/dev/null || true\n");
    }

    private static void appendDnatRule(StringBuilder script, String quotedIface, String gateway,
            boolean gatewayDestination, String protocol, int destinationPort, int targetPort) {
        script.append("iptables -w 5 -t nat -A ").append(NAT_CHAIN)
                .append(" -i ").append(quotedIface);
        if (gatewayDestination) {
            script.append(" -d ").append(RootShell.quote(gateway));
        }
        script.append(" -p ").append(protocol)
                .append(" --dport ").append(destinationPort)
                .append(" -j DNAT --to-destination ")
                .append(RootShell.quote(gateway + ":" + targetPort)).append('\n');
    }

    private static void appendAcceptRule(StringBuilder script, String quotedIface,
            String quotedGateway, String protocol, int port) {
        script.append("iptables -w 5 -A ").append(INPUT_CHAIN)
                .append(" -i ").append(quotedIface)
                .append(" -d ").append(quotedGateway)
                .append(" -p ").append(protocol)
                .append(" --dport ").append(port)
                .append(" -j ACCEPT").append('\n');
    }

    // ------------------------------------------------------------------------------------
    // Validation
    // ------------------------------------------------------------------------------------

    private static String requireIface(String iface) {
        if (iface == null || !IFACE_PATTERN.matcher(iface).matches()) {
            throw new IllegalArgumentException("invalid network interface: " + iface);
        }
        return iface;
    }

    private static int requirePort(String name, int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(name + " out of range: " + port);
        }
        return port;
    }

    /** Validates with {@link DnsWire} and rebuilds a canonical dotted-quad (no leading zeros). */
    private static String canonicalIpv4(String value) {
        try {
            byte[] address = DnsWire.parseIpv4(value);
            return (address[0] & 0xFF) + "." + (address[1] & 0xFF) + "."
                    + (address[2] & 0xFF) + "." + (address[3] & 0xFF);
        } catch (IOException e) {
            throw new IllegalArgumentException("gatewayIp is not an IPv4 literal: " + value, e);
        }
    }

    private static String detail(RootShell.Result result) {
        StringBuilder detail = new StringBuilder();
        if (result.output != null && !result.output.trim().isEmpty()) {
            detail.append(result.output.trim());
        }
        if (result.error != null && !result.error.trim().isEmpty()) {
            if (detail.length() > 0) {
                detail.append('\n');
            }
            detail.append(result.error.trim());
        }
        return detail.length() == 0 ? "(no output)" : detail.toString();
    }
}
