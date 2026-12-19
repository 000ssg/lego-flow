package ssg.legoflow.upnp.ssdp;

import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;

/**
 * The shared environment gate for the L3 SSDP E2E suites — the module's
 * "measure or skip" contract: never let an E2E fail a build for an
 * environment property (an unsupported socket option, a foreign holder of
 * the fixed port, no multicast route). Two gates cover the failure modes
 * the setup-time interface check cannot see:
 *
 * <ul>
 *   <li>{@link #reusePortSupported()} — every L3 rig shape runs two or
 *   more co-located services on the fixed :1900, which needs SO_REUSEPORT;
 *   the Windows JDK does not expose the option (UnsupportedOperationException
 *   on setOption — observed on the windows CI agent, run 134111499609).</li>
 *   <li>{@link #assumeMulticastEgress(NetworkInterface)} — a VPN/corporate
 *   network may expose a multicast-capable interface and let the :1900 bind
 *   and group join succeed, yet have no multicast route, so the first SEND
 *   throws NoRouteToHostException (observed on macOS CI agents, runs
 *   130410383915 / 134111499609). One probe datagram to the group
 *   (unparseable by real UPnP stacks — negligible traffic) turns the
 *   environment failure into a skip.</li>
 * </ul>
 *
 * @since 0.2.0
 */
public final class SsdpMulticastEnv {

    private SsdpMulticastEnv() {
    }

    /**
     * Whether the platform supports {@code SO_REUSEPORT} — the option two
     * or more co-located :1900 services need.
     *
     * @return false where the JDK rejects the option (the Windows JDK)
     */
    public static boolean reusePortSupported() {
        try (var channel = DatagramChannel.open(StandardProtocolFamily.INET)) {
            channel.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            return true;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        } catch (IOException e) {
            // An open failure is not a support verdict — the rig's own
            // bind is the one that skips where the port is refused.
            return true;
        }
    }

    /**
     * Binds :1900 on the given interface and sends one probe datagram to
     * the SSDP group — aborts the test (a skip) where either is refused
     * (a foreign holder of the port, no multicast route).
     *
     * @param iface the multicast-capable interface the rig will use
     */
    public static void assumeMulticastEgress(NetworkInterface iface) {
        try (var probe = DatagramChannel.open(StandardProtocolFamily.INET)
                .setOption(StandardSocketOptions.SO_REUSEADDR, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_TTL, 4)
                .setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                .setOption(StandardSocketOptions.IP_MULTICAST_IF, iface)) {
            try {
                probe.setOption(StandardSocketOptions.SO_REUSEPORT, true);
            } catch (UnsupportedOperationException unsupported) {
                // SO_REUSEPORT unavailable (e.g. the Windows JDK) — SO_REUSEADDR only.
            }
            probe.bind(new InetSocketAddress(SsdpConstants.MULTICAST_PORT));
            probe.send(ByteBuffer.wrap("legoflow-ssdp-e2e-probe".getBytes(StandardCharsets.US_ASCII)),
                    SsdpConstants.getMulticastSocketAddress());
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "SSDP E2E unavailable (multicast egress) — " + e);
        }
    }
}
