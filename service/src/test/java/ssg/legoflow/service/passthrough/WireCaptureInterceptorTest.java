package ssg.legoflow.service.passthrough;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/**
 * Contract tests for the wire-capture interceptor: both directions are
 * recorded with a byte snapshot (the caller's buffer position is left
 * untouched), the entry list is a thread-safe unmodifiable snapshot, and
 * size/clear behave.
 */
class WireCaptureInterceptorTest {

    private ServerSocketChannel server;
    private SocketChannel client;
    private SocketChannel accepted;
    private EstablishedConnection connection;

    @BeforeEach
    void setUp() throws IOException {
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        client = SocketChannel.open();
        client.connect(server.getLocalAddress());
        accepted = server.accept();
        connection = new EstablishedConnection(client, accepted, 8192);
    }

    @AfterEach
    void tearDown() throws IOException {
        connection.close();
        client.close();
        accepted.close();
        server.close();
    }

    @Test
    void capturesLocalToRemoteWithSnapshot() {
        var capture = new WireCaptureInterceptor();
        var data = ByteBuffer.wrap("AB".getBytes(StandardCharsets.UTF_8));
        int positionBefore = data.position();

        ByteBuffer returned = capture.onLocalToRemote(connection, data);

        assertThat(returned).isSameAs(data);
        assertThat(data.position()).as("capture must not mutate the buffer").isEqualTo(positionBefore);
        var entries = capture.getEntries();
        assertThat(entries).hasSize(1);
        var entry = entries.get(0);
        assertThat(entry.direction()).isEqualTo(Direction.LOCAL_TO_REMOTE);
        assertThat(entry.connection()).isSameAs(connection);
        assertThat(entry.data()).isEqualTo("AB".getBytes(StandardCharsets.UTF_8));
        assertThat(entry.timestampMs()).isPositive();
    }

    @Test
    void capturesRemoteToLocal() {
        var capture = new WireCaptureInterceptor();
        capture.onRemoteToLocal(connection, ByteBuffer.wrap("CD".getBytes(StandardCharsets.UTF_8)));
        var entries = capture.getEntries();
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).direction()).isEqualTo(Direction.REMOTE_TO_LOCAL);
        assertThat(entries.get(0).data()).isEqualTo("CD".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void getEntriesIsAnUnmodifiableSnapshot() {
        var capture = new WireCaptureInterceptor();
        capture.onLocalToRemote(connection, ByteBuffer.wrap(new byte[]{1}));
        var snapshot = capture.getEntries();
        assertThatThrownBy(() -> snapshot.add(
                new WireCaptureInterceptor.WireEntry(Direction.LOCAL_TO_REMOTE, 0, connection, new byte[0])))
                .isInstanceOf(UnsupportedOperationException.class);
        // The snapshot is a copy: later captures do not leak into it.
        capture.onLocalToRemote(connection, ByteBuffer.wrap(new byte[]{2}));
        assertThat(snapshot).hasSize(1);
        assertThat(capture.getEntries()).hasSize(2);
    }

    @Test
    void sizeAndClear() {
        var capture = new WireCaptureInterceptor();
        assertThat(capture.size()).isZero();
        capture.onLocalToRemote(connection, ByteBuffer.wrap(new byte[]{1}));
        capture.onRemoteToLocal(connection, ByteBuffer.wrap(new byte[]{2}));
        assertThat(capture.size()).isEqualTo(2);
        capture.clear();
        assertThat(capture.size()).isZero();
        assertThat(capture.getEntries()).isEmpty();
    }
}
