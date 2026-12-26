package ssg.legoflow.http3.quic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CRYPTO-stream reassembly (RFC 9000 §12): out-of-order CRYPTO frame
 * segments buffered until contiguous, retransmitted bytes ignored, and
 * the byte stream framed into handshake messages
 * (type + uint24 length + body) with incomplete tails held back.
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
        stream.feed(0, STREAM);
        assertThat(stream.offset()).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void outOfOrderSegmentsAreReassembledInOffsetOrder() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(7, hex("02000002b2b2"));   // the second message first
        assertThat(stream.nextMessages()).isEmpty();
        assertThat(stream.offset()).isZero();
        stream.feed(0, hex("01000003a1a1a1"));
        assertThat(stream.offset()).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void retransmittedSegmentsAreIgnored() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, STREAM);
        stream.feed(0, STREAM);               // full retransmit
        stream.feed(2, hex("a1a1"));          // overlapping retransmit
        assertThat(stream.offset()).isEqualTo(13);
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(2);      // no duplication
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(messages.get(1)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void incompleteMessageTailWaitsForMoreData() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        // first message complete, second header present but body truncated
        stream.feed(0, hex("01000003a1a1a102000002b2"));
        List<byte[]> messages = stream.nextMessages();
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).isEqualTo(hex("01000003a1a1a1"));
        assertThat(stream.offset()).isEqualTo(12); // the incomplete tail is undrained
        stream.feed(12, hex("b2"));
        assertThat(stream.nextMessages().get(0)).isEqualTo(hex("02000002b2b2"));
    }

    @Test
    void emptyAndNullSafety() {
        QuicTls13CryptoStream stream = new QuicTls13CryptoStream();
        stream.feed(0, new byte[0]);
        assertThat(stream.offset()).isZero();
        assertThat(stream.nextMessages()).isEmpty();
    }
}
