package ssg.legoflow.upnp.ssdp.service;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.ServiceDescriptor;
import ssg.legoflow.service.user.ServiceUser;
import ssg.legoflow.upnp.ssdp.SsdpService;
import java.net.NetworkInterface;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit suite for the service-branch SSDP endpoint (enforce_dpdf Phase 15):
 * builder surface, the unstarted managed core available from build time,
 * state before connect, handler creation. The round-trip behavior is
 * covered by {@code SsdpServiceBranchE2ETest} (the manager rig + real
 * multicast loopback).
 */
class SsdpServiceServiceTest {

    private static NetworkInterface iface() throws java.net.SocketException {
        var ni = NetworkInterface.getByIndex(1);
        assertThat(ni).as("default interface").isNotNull();
        return ni;
    }

    @Test
    void testBuilderBasic() throws java.net.SocketException {
        var svc = SsdpServiceService.builder(iface())
                .name("my-ssdp").priority(50).dependencies("network").build();
        ServiceDescriptor desc = svc.getDescriptor();
        assertThat(desc.name()).isEqualTo("my-ssdp");
        assertThat(desc.priority()).isEqualTo(50);
        assertThat(desc.dependencies()).contains("network");
    }

    @Test
    void testInitialState() throws java.net.SocketException {
        var svc = SsdpServiceService.builder(iface()).build();
        assertThat(svc.isConnected()).isFalse();
        assertThat(svc.localPort()).isEqualTo(-1);
    }

    @Test
    void testCoreAvailableFromBuildTime() throws java.net.SocketException {
        // The shared core is the unstarted managed SsdpService — device
        // identities can be registered before connect().
        var svc = SsdpServiceService.builder(iface()).build();
        assertThat(svc.core()).isNotNull();
        assertThat(svc.core().isRunning()).isFalse();

        svc.core().registerDevice(new SsdpService.DeviceIdentity(
                "http://host/desc.xml", "upnp:rootdevice",
                "uuid:l1::upnp:rootdevice", "LegoFlow/0.2", 1800));
        assertThat(svc.core().registeredDevices())
                .extracting(SsdpService.DeviceIdentity::usn)
                .contains("uuid:l1::upnp:rootdevice");
    }

    @Test
    void testTtlDefaultIsUdaFour() throws java.net.SocketException {
        var svc = SsdpServiceService.builder(iface()).build();
        assertThat(svc.core().getMulticastTtl()).isEqualTo(SsdpService.DEFAULT_MULTICAST_TTL);
    }

    @Test
    void testBuilderTtlValidation() throws java.net.SocketException {
        assertThatThrownBy(() -> SsdpServiceService.builder(iface()).multicastTtl(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SsdpServiceService.builder(iface()).multicastTtl(256))
                .isInstanceOf(IllegalArgumentException.class);
        // The UDA default passes.
        assertThatCode(() -> SsdpServiceService.builder(iface()).multicastTtl(4)).doesNotThrowAnyException();
    }

    @Test
    void testBuilderNullInterface() {
        assertThatThrownBy(() -> SsdpServiceService.builder(null).build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void testChannelHandlerUnavailableBeforeConnect() throws java.net.SocketException {
        var svc = SsdpServiceService.builder(iface()).build();
        // The handler is wired during connect (it needs the channel).
        assertThatThrownBy(svc::createChannelHandler)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect()");
    }

    @Test
    void testDisconnectBeforeConnect() throws java.net.SocketException {
        var svc = SsdpServiceService.builder(iface()).build();
        var ctx = new DefaultServiceContext(ServiceUser.anonymous());
        assertThatCode(() -> svc.disconnect(ctx)).doesNotThrowAnyException();
    }
}
