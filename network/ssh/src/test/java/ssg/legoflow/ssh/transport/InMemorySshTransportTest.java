package ssg.legoflow.ssh.transport;

import org.junit.jupiter.api.Test;
import ssg.legoflow.service.channel.InMemoryByteTransport.TcpSemantics;
import ssg.legoflow.service.channel.InMemoryByteTransport;
import java.nio.ByteBuffer;
import static org.assertj.core.api.Assertions.*;

/**
 * Tests for SSH transport using generic InMemoryByteTransport.
 */
class InMemorySshTransportTest {

    @Test
    void testCreatePair() {
        var pair = InMemoryByteTransport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0].isOpen()).isTrue();
        assertThat(pair[1].isOpen()).isTrue();
    }

    @Test
    void testSshPairCarriesBytesBothWays() {
        // the SSH-flavored factory wires four distinct queues (D-5) and
        // cross-links the peers — verify a round trip in each direction
        var pair = InMemorySshTransport.createPair();
        assertThat(pair).hasSize(2);

        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2, 3}));
        ByteBuffer in1 = ByteBuffer.allocate(8);
        int n1 = pair[1].receive(in1);
        in1.flip();
        assertThat(n1).isEqualTo(3);
        byte[] r1 = new byte[n1];
        in1.get(r1);
        assertThat(r1).containsExactly(1, 2, 3);

        pair[1].send(ByteBuffer.wrap(new byte[]{9}));
        ByteBuffer in2 = ByteBuffer.allocate(8);
        int n2 = pair[0].receive(in2);
        in2.flip();
        assertThat(n2).isEqualTo(1);
        assertThat(in2.get()).isEqualTo((byte) 9);

        pair[0].close();
        pair[1].close();
    }

    @Test
    void testSendReceive() {
        var pair = InMemoryByteTransport.createPair();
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
        var pair = InMemoryByteTransport.createPair();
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
        var pair = InMemoryByteTransport.createPair();
        pair[0].close();
        assertThat(pair[0].isOpen()).isFalse();
        int n = pair[0].receive(ByteBuffer.allocate(10));
        assertThat(n).isEqualTo(-1);
    }

    @Test
    void testSendAfterClose() {
        var pair = InMemoryByteTransport.createPair();
        pair[0].close();
        pair[0].send(ByteBuffer.wrap(new byte[]{1}));
    }

    @Test
    void testMultipleSends() {
        var pair = InMemoryByteTransport.createPair();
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
