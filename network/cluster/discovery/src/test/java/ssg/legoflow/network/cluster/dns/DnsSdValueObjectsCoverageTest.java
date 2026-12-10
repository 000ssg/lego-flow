package ssg.legoflow.network.cluster.dns;

import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Coverage tests for the validation branches, object contracts, and the
 * socket-creation FAILURE paths of the DNS-SD value objects and lifecycle
 * entry points.
 *
 * <p>The socket-failure paths use a non-local address (192.0.2.1,
 * TEST-NET-1): {@code MulticastSocket.setInterface() + joinGroup()} throws
 * {@code SocketException("No network interface found with address ...")}
 * on both Linux and macOS (verified empirically), so the constructor
 * catch blocks — and the wrappers around them — are exercised
 * deterministically without occupying port 5353.
 *
 * @since 0.2.0
 */
class DnsSdValueObjectsCoverageTest {

    private static InetAddress foreignInterface() throws Exception {
        return InetAddress.getByName("192.0.2.1");
    }

    // --- DnsSdConfig validation ---

    @Test
    void configPortOutOfRangeThrows() {
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(70000).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("port");
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(-1).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("port");
    }

    @Test
    void configNonPositiveTtlThrows() {
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(1)
                .ttl(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(1)
                .ttl(Duration.ofSeconds(-1)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
    }

    @Test
    void configBlankInstanceNameThrows() {
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName(" ").port(1).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instanceName");
    }

    @Test
    void configNonPositiveProbeIntervalThrows() {
        assertThatThrownBy(() -> DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(1)
                .probeInterval(Duration.ofMillis(-1)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("probeInterval");
    }

    @Test
    void configBuilderTxtAttributesRoundTrip() {
        var config = DnsSdConfig.builder()
                .serviceType("_x._tcp")
                .instanceName("n")
                .port(1)
                .txtAttributes(Map.of("a", "1", "b", "2"))
                .build();
        assertThat(config.txtAttributes()).containsExactlyInAnyOrderEntriesOf(Map.of("a", "1", "b", "2"));
    }

    // --- DnsSdServiceRecord validation + object contract ---

    private static DnsSdServiceRecord.Builder baseRecord() {
        return DnsSdServiceRecord.builder()
                .serviceType("_x._tcp")
                .domain("local")
                .instanceName("n")
                .targetAddress(InetAddress.getLoopbackAddress())
                .port(80);
    }

    @Test
    void serviceRecordValidationBranches() {
        assertThatThrownBy(() -> DnsSdServiceRecord.builder()
                .serviceType(" ")
                .domain("local")
                .instanceName("n")
                .targetAddress(InetAddress.getLoopbackAddress())
                .port(80).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("serviceType");
        assertThatThrownBy(() -> baseRecord().port(-1).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("port");
        assertThatThrownBy(() -> baseRecord().priority(99999).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority");
        assertThatThrownBy(() -> baseRecord().weight(99999).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("weight");
        assertThatThrownBy(() -> baseRecord().ttl(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
    }

    @Test
    void serviceRecordEqualsHashCodeToString() throws Exception {
        var a = DnsSdServiceRecord.builder().serviceType("_x._tcp").domain("local")
                .instanceName("same").targetAddress(InetAddress.getLoopbackAddress()).port(1).build();
        var b = DnsSdServiceRecord.builder().serviceType("_x._tcp").domain("local")
                .instanceName("same").targetAddress(InetAddress.getLoopbackAddress()).port(2).build();
        var c = DnsSdServiceRecord.builder().serviceType("_x._tcp").domain("local")
                .instanceName("other").targetAddress(InetAddress.getLoopbackAddress()).port(1).build();
        assertThat(a).isEqualTo(a); // self
        assertThat(a).isEqualTo(b); // identity is the instance FQDN, not the port
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
        assertThat(a).isNotEqualTo(c);
        assertThat(a).isNotEqualTo(null);
        assertThat(a).isNotEqualTo("string");
        assertThat(a.toString()).contains("same").contains("_x._tcp.local");
    }

    // --- DnsSdRecordBuilder TXT escaping ---

    @Test
    void unescapeTxtValueHandlesValidAndInvalidEscapes() {
        // Only \\ and \" are unescaped; any other \X keeps the backslash.
        // Input chars: a \ \ b \ " c \ q  ->  output: a \ b " c \ q
        assertThat(DnsSdRecordBuilder.unescapeTxtValue("a\\\\b\\\"c\\q")).isEqualTo("a\\b\"c\\q");
        assertThat(DnsSdRecordBuilder.unescapeTxtValue("plain")).isEqualTo("plain");
        assertThatThrownBy(() -> DnsSdRecordBuilder.unescapeTxtValue(null))
                .isInstanceOf(NullPointerException.class);
    }

    // --- MdnsInterfaceManager filter branch ---

    @Test
    void interfaceManagerFilterCanRejectAll() throws Exception {
        // A filter that rejects every interface exercises the
        // predicate-false branch and yields an empty list.
        assertThat(MdnsInterfaceManager.discoverMdnsInterfaces(iface -> false)).isEmpty();
    }

    // --- socket-creation failure paths (deterministic, both platforms) ---

    @Test
    void querierConstructionFailsOnNonLocalInterface() throws Exception {
        assertThatThrownBy(() -> new MdnsQuerier(foreignInterface()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("querier socket");
    }

    @Test
    void responderConstructionFailsOnNonLocalInterface() throws Exception {
        var rec = DnsSdServiceRecord.builder().serviceType("_x._tcp").domain("local")
                .instanceName("n").targetAddress(InetAddress.getLoopbackAddress()).port(80).build();
        assertThatThrownBy(() -> new MdnsResponder(rec, foreignInterface()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("responder socket");
    }

    @Test
    void discoveryStartFailsOnNonLocalInterface() throws Exception {
        var config = DnsSdConfig.builder()
                .serviceType("_x._tcp").instanceName("n").port(80)
                .bindAddress(foreignInterface())
                .build();
        var discovery = new DnsSdDiscovery(config);
        assertThatThrownBy(discovery::start)
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to start DNS-SD discovery");
    }

    @Test
    void conflictResolverProbeFailsOnNonLocalInterface() throws Exception {
        var resolver = new MdnsConflictResolver(1, Duration.ofMillis(100), foreignInterface());
        var future = resolver.probe("n._x._tcp.local.", InetAddress.getLoopbackAddress());
        // The probe task runs on a virtual thread — bounded poll for the
        // exceptional completion (D-38 state-poll scale).
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (!future.isCompletedExceptionally()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("probe future did not complete exceptionally within 30 s");
            }
            Thread.sleep(10);
        }
        // exceptionNow() (JDK 19+) returns the raw thrown exception.
        assertThat(future.exceptionNow())
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("probe socket");
    }
}
