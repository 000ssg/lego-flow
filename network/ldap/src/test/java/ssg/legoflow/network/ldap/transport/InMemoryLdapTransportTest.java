package ssg.legoflow.network.ldap.transport;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.ldap.codec.LdapCodec;
import ssg.legoflow.network.ldap.protocol.*;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

/**
 * L2 tests for {@link InMemoryLdapTransport} — the in-memory pair the
 * transport-agnostic core is driven through (enforce_dpdf Phase 5).
 *
 * <p>The pre-Phase-5 copy of this file tested the generic service-module
 * {@code InMemoryTransport} instead of the LDAP class; the suite now
 * drives the real pair, including the D-5 multi-chunk ordering regression
 * (the old two-queue wiring let the async delivery thread poll and
 * re-offer the same queue, reordering chunks under a concurrent reader).
 */
class InMemoryLdapTransportTest {

    @Test
    void testCreatePair() {
        var pair = InMemoryLdapTransport.createPair();
        assertThat(pair).hasSize(2);
        assertThat(pair[0]).isInstanceOf(LdapTransport.class);
        assertThat(pair[1]).isInstanceOf(LdapTransport.class);
        assertThat(pair[0].isOpen()).isTrue();
        assertThat(pair[1].isOpen()).isTrue();
    }

    @Test
    void testSendReceive() throws Exception {
        var pair = InMemoryLdapTransport.createPair();
        byte[] data = {1, 2, 3, 4, 5};
        pair[0].send(ByteBuffer.wrap(data));

        var buf = ByteBuffer.allocate(10);
        int n = pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
        buf.flip();
        assertThat(n).isEqualTo(5);
        byte[] received = new byte[n];
        buf.get(received);
        assertThat(received).isEqualTo(data);
    }

    @Test
    void testBidirectional() throws Exception {
        var pair = InMemoryLdapTransport.createPair();
        pair[0].send(ByteBuffer.wrap(new byte[]{1, 2}));
        pair[1].send(ByteBuffer.wrap(new byte[]{3, 4}));

        var buf1 = ByteBuffer.allocate(10);
        assertThat(pair[1].receiveWithTimeout(buf1, 5, TimeUnit.SECONDS)).isEqualTo(2);
        buf1.flip();
        assertThat(buf1.get()).isEqualTo((byte) 1);
        assertThat(buf1.get()).isEqualTo((byte) 2);

        var buf2 = ByteBuffer.allocate(10);
        assertThat(pair[0].receiveWithTimeout(buf2, 5, TimeUnit.SECONDS)).isEqualTo(2);
        buf2.flip();
        assertThat(buf2.get()).isEqualTo((byte) 3);
        assertThat(buf2.get()).isEqualTo((byte) 4);
    }

    @Test
    void testMultiChunkOrdering() throws Exception {
        // D-5 regression: a complete message delivered in many small
        // chunks must arrive in order under async delivery + a
        // concurrent reader (the two-queue wiring rotated the shared
        // queue and reordered bytes here).
        var pair = InMemoryLdapTransport.createPair();
        byte[] wire = LdapCodec.encodeToBytes(LdapMessage.of(1,
                BindRequest.simple("cn=admin,dc=example,dc=com", "secret")));
        for (int i = 0; i < wire.length; i += 3) {
            int len = Math.min(3, wire.length - i);
            pair[0].send(ByteBuffer.wrap(wire, i, len));
        }

        var reader = new Thread(() -> {
            try {
                var buf = ByteBuffer.allocate(wire.length);
                int n = pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
                if (n < wire.length) {
                    // short read — keep reading until the ring drains
                    while (buf.hasRemaining()) {
                        n += pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
                    }
                }
                buf.flip();
                byte[] received = new byte[n];
                buf.get(received, 0, n);
                if (!java.util.Arrays.equals(received, wire)) {
                    throw new AssertionError("multi-chunk stream reordered");
                }
            } catch (Exception e) {
                throw new AssertionError("reader failed: " + e, e);
            }
        }, "ldap-inmemory-reader");
        reader.start();
        reader.join(5000);
        assertThat(reader.isAlive()).isFalse();
    }

    @Test
    void testCodecRoundTripOverPair() throws Exception {
        var pair = InMemoryLdapTransport.createPair();
        var request = LdapMessage.of(7, BindRequest.simple("cn=x,dc=example,dc=com", "pw"));
        byte[] wire = LdapCodec.encodeToBytes(request);

        // Split across a non-trivial boundary.
        int split = wire.length / 2;
        pair[0].send(ByteBuffer.wrap(wire, 0, split));
        pair[0].send(ByteBuffer.wrap(wire, split, wire.length - split));

        var codec = new LdapCodec();
        var buf = ByteBuffer.allocate(wire.length);
        int n = pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
        while (buf.hasRemaining()) {
            n += pair[1].receiveWithTimeout(buf, 5, TimeUnit.SECONDS);
        }
        buf.flip();
        List<LdapMessage> messages = codec.decodeStream(buf);
        assertThat(messages).hasSize(1);
        LdapMessage decoded = messages.get(0);
        assertThat(decoded.messageId()).isEqualTo(7);
        assertThat(decoded.protocolOp()).isInstanceOf(BindRequest.class);
    }

    @Test
    void testCloseStopsReceive() {
        var pair = InMemoryLdapTransport.createPair();
        pair[0].close();
        assertThat(pair[0].isOpen()).isFalse();
        int n = pair[0].receive(ByteBuffer.allocate(10));
        assertThat(n).isEqualTo(-1);
    }
}
