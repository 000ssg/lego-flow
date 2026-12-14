package ssg.legoflow.service.channel;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the generic TCP client factory: connect/connectChannel
 * against a loopback listener, and the connection-refused failure path.
 */
class TcpClientTest {

    private static int freePort() throws IOException {
        try (var probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    @Test
    void connectReturnsAConnectedSocket() throws Exception {
        var listener = new ServerSocket(0);
        var acceptor = Thread.ofVirtual().start(() -> {
            try (var accepted = listener.accept()) {
                accepted.getOutputStream().write(7);
                accepted.getOutputStream().flush();
            } catch (IOException ignored) { /* test teardown */ }
        });
        var socket = TcpClient.connect("127.0.0.1", listener.getLocalPort());
        assertThat(socket.isConnected()).isTrue();
        assertThat(((InetSocketAddress) socket.getRemoteSocketAddress()).getPort())
                .isEqualTo(listener.getLocalPort());

        var in = new byte[1];
        socket.getInputStream().read(in);
        assertThat((int) in[0]).isEqualTo(7);
        socket.close();
        acceptor.join(TimeUnit.SECONDS.toMillis(5));
        listener.close();
    }

    @Test
    void connectChannelReturnsAConnectedChannel() throws Exception {
        var listener = new ServerSocket(0);
        var acceptor = Thread.ofVirtual().start(() -> {
            try {
                listener.accept().close();
            } catch (IOException ignored) { /* test teardown */ }
        });
        var channel = TcpClient.connectChannel("127.0.0.1", listener.getLocalPort());
        try {
            assertThat(channel.isConnected()).isTrue();
            assertThat(((InetSocketAddress) channel.getRemoteAddress()).getPort())
                    .isEqualTo(listener.getLocalPort());
        } finally {
            channel.close();
            acceptor.join(TimeUnit.SECONDS.toMillis(5));
            listener.close();
        }
    }

    @Test
    void connectToAClosedPortThrows() throws IOException {
        final int port = freePort();
        assertThatThrownBy(() -> TcpClient.connect("127.0.0.1", port))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> TcpClient.connectChannel("127.0.0.1", port))
                .isInstanceOf(IOException.class);
    }
}
