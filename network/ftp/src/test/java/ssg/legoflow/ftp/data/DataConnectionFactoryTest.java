package ssg.legoflow.ftp.data;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetAddress;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link DataConnectionFactory}.
 *
 * <p>Note (enforce_dpdf 4.3): listener-side connections (active client,
 * passive server) bind in the constructor — tests construct them on
 * loopback and close them, so no port is held past the assertion.
 */
class DataConnectionFactoryTest {

    @Test
    void testCreateActiveServer() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        ActiveDataConnection conn = DataConnectionFactory.createActiveServer(addr, 12345);
        assertThat(conn).isNotNull();
        assertThat(conn.getAddress()).isEqualTo(addr);
        assertThat(conn.getPort()).isEqualTo(12345);
    }

    @Test
    void testCreateActiveClient() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        var conn = DataConnectionFactory.createActiveClient(addr, 0);
        try {
            assertThat(conn).isNotNull();
            assertThat(conn.getAddress()).isEqualTo(addr);
            assertThat(conn.getPort()).isEqualTo(0);
            assertThat(conn.localPort()).isGreaterThan(0); // listener bound in the constructor
        } finally {
            conn.close();
        }
    }

    @Test
    void testCreatePassiveServer() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        var conn = DataConnectionFactory.createPassiveServer(addr, 0);
        try {
            assertThat(conn).isNotNull();
            assertThat(conn.getAddress()).isEqualTo(addr);
            assertThat(conn.localPort()).isGreaterThan(0); // listener bound in the constructor
        } finally {
            conn.close();
        }
    }

    @Test
    void testCreatePassiveClient() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        PassiveDataConnection conn = DataConnectionFactory.createPassiveClient(addr, 9876);
        assertThat(conn).isNotNull();
        assertThat(conn.getAddress()).isEqualTo(addr);
    }

    @Test
    void testFactoryWithLoopbackAddress() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();

        ActiveDataConnection activeServer = DataConnectionFactory.createActiveServer(loopback, 1000);
        assertThat(activeServer).isInstanceOf(ActiveDataConnection.class);
        assertThat(activeServer.getAddress()).isEqualTo(loopback);

        ActiveDataConnection activeClient = DataConnectionFactory.createActiveClient(loopback, 0);
        PassiveDataConnection passiveServer = DataConnectionFactory.createPassiveServer(loopback, 0);
        try {
            assertThat(activeClient).isInstanceOf(ActiveDataConnection.class);
            assertThat(passiveServer).isInstanceOf(PassiveDataConnection.class);
        } finally {
            activeClient.close();
            passiveServer.close();
        }

        PassiveDataConnection passiveClient = DataConnectionFactory.createPassiveClient(loopback, 4000);
        assertThat(passiveClient).isInstanceOf(PassiveDataConnection.class);
    }

    @Test
    void testFactoryWithConnectSideOnly() throws Exception {
        // Connect-side connections (active server, passive client) bind
        // nothing in the constructor — no cleanup needed.
        InetAddress loopback = InetAddress.getLoopbackAddress();
        ActiveDataConnection conn1 = DataConnectionFactory.createActiveServer(loopback, 100);
        assertThat(conn1.getPort()).isEqualTo(100);

        PassiveDataConnection conn2 = DataConnectionFactory.createPassiveClient(loopback, 200);
        assertThat(conn2.getAddress()).isEqualTo(loopback);
    }

    @Test
    void testFactoryWithHighPorts() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();

        ActiveDataConnection active = DataConnectionFactory.createActiveClient(loopback, 0);
        PassiveDataConnection passive = DataConnectionFactory.createPassiveServer(loopback, 0);
        try {
            assertThat(active.getPort()).isEqualTo(0);
            assertThat(passive.getAddress()).isEqualTo(loopback);
        } finally {
            active.close();
            passive.close();
        }
    }

    @Test
    void testActiveServerConnectionIsCorrectType() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        DataConnection conn = DataConnectionFactory.createActiveServer(addr, 12345);
        assertThat(conn).isInstanceOf(ActiveDataConnection.class);
        assertThat(conn).isNotInstanceOf(PassiveDataConnection.class);
    }

    @Test
    void testPassiveClientConnectionIsCorrectType() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        DataConnection conn = DataConnectionFactory.createPassiveClient(addr, 9876);
        assertThat(conn).isInstanceOf(PassiveDataConnection.class);
        assertThat(conn).isNotInstanceOf(ActiveDataConnection.class);
    }

    /**
     * Socket-branch source: the four factory directions return working
     * connections of the right kind.
     */
    @Test
    void testSocketDataConnectionSource() throws Exception {
        var source = new SocketDataConnectionSource();
        InetAddress loopback = InetAddress.getLoopbackAddress();

        var passiveClient = source.passiveClient(loopback, 9876);
        assertThat(passiveClient).isInstanceOf(PassiveDataConnection.class);

        var activeClient = source.activeClient(loopback);
        var passiveServer = source.passiveServer(loopback, 0);
        var activeServer = source.activeServer(loopback, 1000);
        try {
            assertThat(activeClient).isInstanceOf(ActiveDataConnection.class);
            assertThat(passiveServer).isInstanceOf(PassiveDataConnection.class);
            assertThat(activeServer).isInstanceOf(ActiveDataConnection.class);
            assertThat(activeClient.localPort()).isGreaterThan(0);
            assertThat(passiveServer.localPort()).isGreaterThan(0);
        } finally {
            activeClient.close();
            passiveServer.close();
        }
    }
}
