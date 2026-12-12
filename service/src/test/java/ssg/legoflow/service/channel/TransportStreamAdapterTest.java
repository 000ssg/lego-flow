package ssg.legoflow.service.channel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the generic socket stream adapter: stream/channel
 * accessors, a byte round-trip over the channels, close propagates to
 * the socket, and the constructor fails on a closed socket.
 */
class TransportStreamAdapterTest {

    private ServerSocket server;
    private Socket accepted;
    private Socket client;

    @AfterEach
    void tearDown() throws IOException {
        if (client != null) client.close();
        if (accepted != null) accepted.close();
        if (server != null) server.close();
    }

    private TransportStreamAdapter adapter() throws IOException {
        server = new ServerSocket(0);
        client = new Socket("127.0.0.1", server.getLocalPort());
        accepted = server.accept();
        return new TransportStreamAdapter(client);
    }

    @Test
    void exposesStreamsOfTheSocket() throws Exception {
        var adapter = adapter();
        assertThat(adapter.getSocket()).isSameAs(client);
        assertThat(adapter.getInputStream()).isNotNull();
        assertThat(adapter.getOutputStream()).isNotNull();
        adapter.close();
    }

    @Test
    void channelsRoundTripBytes() throws Exception {
        var adapter = adapter();
        byte[] data = {1, 2, 3, 4, 5};
        adapter.writableChannel().write(ByteBuffer.wrap(data));
        var in = new byte[data.length];
        int n = 0;
        while (n < in.length) {
            int r = accepted.getInputStream().read(in, n, in.length - n);
            assertThat(r).isGreaterThan(0);
            n += r;
        }
        assertThat(in).isEqualTo(data);
        adapter.close();
    }

    @Test
    void readableChannelReadsPeerWrites() throws Exception {
        var adapter = adapter();
        accepted.getOutputStream().write(new byte[]{9, 9});
        byte[] in = new byte[2];
        int n = 0;
        while (n < in.length) n += adapter.readableChannel().read(ByteBuffer.wrap(in, n, in.length - n));
        assertThat(in).isEqualTo(new byte[]{9, 9});
        adapter.close();
    }

    @Test
    void closeClosesTheSocket() throws Exception {
        var adapter = adapter();
        adapter.close();
        assertThat(client.isConnected()).isTrue();
        assertThat(client.isClosed()).isTrue();
    }

    @Test
    void constructorRejectsAClosedSocket() throws Exception {
        var dead = new Socket();
        dead.close();
        assertThatThrownBy(() -> new TransportStreamAdapter(dead))
                .isInstanceOf(IOException.class);
    }
}
