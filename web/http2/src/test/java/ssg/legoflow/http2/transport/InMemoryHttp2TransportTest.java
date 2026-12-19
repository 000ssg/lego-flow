package ssg.legoflow.http2.transport;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.channel.InMemoryByteTransport.TcpSemantics;
import ssg.legoflow.service.channel.InMemoryTransport;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for HTTP/2 transport using generic InMemoryTransport.
 */
class InMemoryHttp2TransportTest {

    @Test
    void testCreatePair() {
        var pair = InMemoryTransport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0].isOpen()).isTrue();
        assertThat(pair[1].isOpen()).isTrue();
    }

    @Test
    void testSendReceive() {
        var pair = InMemoryTransport.createPair();
        byte[] data = {1, 2, 3, 4, 5};
        pair[0].send(ByteBuffer.wrap(data));

        ByteBuffer buf = ByteBuffer.allocate(10);
        int n = pair[1].receive(buf);
        buf.flip();
        assertThat(n).isEqualTo(5);
        byte[] received = new byte[n];
        buf.get(received);
        assertThat(received).isEqualTo(data);
    }

    @Test
    void testBidirectional() {
        var pair = InMemoryTransport.createPair();
        pair[0].withTcpSemantics(TcpSemantics.NONE);
        pair[1].withTcpSemantics(TcpSemantics.NONE);
        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2}));
        pair[1].send(ByteBuffer.wrap(new byte[]{3, 4}));

        ByteBuffer buf1 = ByteBuffer.allocate(10);
        pair[1].receive(buf1);
        buf1.flip();
        assertThat(buf1.get()).isEqualTo((byte) 1);
        assertThat(buf1.get()).isEqualTo((byte) 2);

        ByteBuffer buf2 = ByteBuffer.allocate(10);
        pair[0].receive(buf2);
        buf2.flip();
        assertThat(buf2.get()).isEqualTo((byte) 3);
        assertThat(buf2.get()).isEqualTo((byte) 4);
    }

    @Test
    void testCloseStopsReceive() {
        var pair = InMemoryTransport.createPair();
        pair[0].close();
        assertThat(pair[0].isOpen()).isFalse();
        int n = pair[0].receive(ByteBuffer.allocate(10));
        assertThat(n).isEqualTo(-1);
    }

    @Test
    void testSendAfterClose() {
        var pair = InMemoryTransport.createPair();
        pair[0].close();
        pair[0].send(ByteBuffer.wrap(new byte[]{1}));
    }

    @Test
    void testHttp2PairCreateAndExchange() {
        // The http2-specific pair (four direction-specific deques, WIP.md D-5)
        var pair = InMemoryHttp2Transport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0].isOpen()).isTrue();
        assertThat(pair[1].isOpen()).isTrue();

        byte[] data = {9, 8, 7};
        pair[0].send(ByteBuffer.wrap(data));
        var buf = ByteBuffer.allocate(10);
        int n = pair[1].receive(buf);
        buf.flip();
        assertThat(n).isEqualTo(3);
        byte[] received = new byte[n];
        buf.get(received);
        assertThat(received).isEqualTo(data);
    }

    @Test
    void testMultipleSends() {
        var pair = InMemoryTransport.createPair();
        pair[0].withTcpSemantics(TcpSemantics.NONE);
        pair[1].withTcpSemantics(TcpSemantics.NONE);
        pair[0].send(ByteBuffer.wrap(new byte[]{1}));
        pair[0].send(ByteBuffer.wrap(new byte[]{2}));
        pair[0].send(ByteBuffer.wrap(new byte[]{3}));

        ByteBuffer buf = ByteBuffer.allocate(1);

        pair[1].receive(buf);
        buf.flip();
        assertThat(buf.get()).isEqualTo((byte) 1);

        buf.clear();
        pair[1].receive(buf);
        buf.flip();
        assertThat(buf.get()).isEqualTo((byte) 2);

        buf.clear();
        pair[1].receive(buf);
        buf.flip();
        assertThat(buf.get()).isEqualTo((byte) 3);
    }
}
