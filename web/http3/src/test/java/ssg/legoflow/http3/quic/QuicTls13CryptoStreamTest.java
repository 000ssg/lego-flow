package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CRYPTO-stream reassembly over per-encryption-level flows (RFC 9001 §4):
 * out-of-order CRYPTO frame segments buffered until contiguous, retransmitted
 * bytes ignored, each flow framed into handshake messages (type + uint24
 * length + body) with incomplete tails held back, and a shallower flow's
 * incomplete tail blocking the deeper flows (the TLS message order).
 */
class QuicTls13CryptoStreamTest {

    /**
     * Two fake handshake messages: [0x01, len=3, aaa] (7 bytes, offsets
     * 0-6) and [0x02, len=2, bb] (6 bytes, offsets 7-12) — 13 bytes total.
     */
    private static final byte[] STREAM =
            hex("01000003a1a1a102000002b2b2");

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    @Test
    void contiguousFeedYieldsCompleteMessages() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 0, STREAM);
        assertThat(stream.offset(0)).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void outOfOrderSegmentsAreReassembledInOffsetOrder() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 7, hex("02000002b2b2"));   // the second message first
        assertThat(stream.nextMessages()).isEmpty();
        assertThat(stream.offset(0)).isZero();
        stream.feed(0, 0, hex("01000003a1a1a1"));
        assertThat(stream.offset(0)).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void retransmittedSegmentsAreIgnored() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 0, STREAM);
        stream.feed(0, 0, STREAM);               // full retransmit
        stream.feed(0, 2, hex("a1a1"));          // overlapping retransmit
        assertThat(stream.offset(0)).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);      // no duplication
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void incompleteMessageTailWaitsForMoreData() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        // first message complete, second header present but body truncated
        stream.feed(0, 0, hex("01000003a1a1a102000002b2"));
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(stream.offset(0)).isEqualTo(12); // the incomplete tail is undrained
        stream.feed(0, 12, hex("b2"));
        assertThat(stream.nextMessages().get(0)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void emptyAndNullSafety() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 0, new byte[0]);
        assertThat(stream.offset(0)).isZero();
        assertThat(stream.nextMessages()).isEmpty();
    }

    /**
     * The aioquic server shape the C6a interop pins: the Initial packet
     * carries the ServerHello in the INITIAL flow; the COALESCED Handshake
     * packet carries EE(+Certificate+CV+Finished) in the HANDSHAKE flow at
     * offset 0 — NOT after the ServerHello in one global stream
     * (RFC 9001 §4: "If the packet is from a new encryption level, it is
     * saved for later processing by TLS"). Each flow keeps its own offsets.
     */
    @Test
    void flowsAreIndependentPerEncryptionLevel() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 0, hex("020000051616161616"));  // INITIAL flow: ServerHello
        stream.feed(1, 0, hex("0e0000040e0e0e0e"));    // HANDSHAKE flow: EE at offset 0
        assertThat(stream.offset(0)).isEqualTo(9);
        assertThat(stream.offset(1)).isEqualTo(8);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("020000051616161616"));
        assertThat(messages.get(1)).isEqualTo(hex("0e0000040e0e0e0e"));
    }

    /**
     * A shallower flow with an incomplete trailing message blocks the
     * deeper flows — the state machine consumes messages in order, and
     * the deeper flow's bytes are only meaningful after this one's
     * messages (RFC 9001 §4 "saved for later processing").
     */
    @Test
    void incompleteShallowerFlowBlocksDeeperFlows() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, 0, hex("020000051616"));         // INITIAL: truncated ServerHello
        stream.feed(1, 0, hex("0e0000040e0e0e0e"));     // HANDSHAKE: complete EE
        assertThat(stream.nextMessages()).isEmpty();    // the deeper flow waits
        stream.feed(0, 6, hex("161616"));               // completes the ServerHello
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("020000051616161616"));
        assertThat(messages.get(1)).isEqualTo(hex("0e0000040e0e0e0e"));
    }
}
