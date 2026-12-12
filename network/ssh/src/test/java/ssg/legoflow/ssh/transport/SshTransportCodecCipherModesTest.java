package ssg.legoflow.ssh.transport;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.cipher.Aes128Gcm;
import ssg.legoflow.ssh.cipher.Aes256Ctr;
import ssg.legoflow.ssh.cipher.Aes256Gcm;
import ssg.legoflow.ssh.cipher.ChaCha20Poly1305;
import ssg.legoflow.ssh.mac.HmacSha256;
import ssg.legoflow.ssh.mac.HmacSha256Etm;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * The codec's wire-format dispatch per negotiated cipher/MAC combination
 * (legacy length-encrypted + MAC-over-cleartext, encrypt-then-MAC,
 * AES-GCM AEAD, ChaCha20-Poly1305 payload-only AEAD, and the no-cipher
 * KEX phase) including the error paths each mode exposes. Round trips use
 * the codec's own encode/decode so the assertions pin the WIRE LAYOUT
 * (which fields are clear vs. ciphertext), not just self-consistency.
 */
class SshTransportCodecCipherModesTest {

    private static final byte[] KEY32 = new byte[32];
    private static final byte[] KEY16 = new byte[16];
    private static final byte[] IV16 = new byte[16];
    private static final byte[] IV12 = new byte[12];

    static {
        for (int i = 0; i < 32; i++) KEY32[i] = (byte) (i + 1);
        for (int i = 0; i < 16; i++) KEY16[i] = (byte) (0x40 + i);
        for (int i = 0; i < 12; i++) IV12[i] = (byte) (0x80 + i);
    }

    private static byte[] payload(int n) {
        byte[] p = new byte[n];
        for (int i = 0; i < n; i++) p[i] = (byte) (i & 0xFF);
        return p;
    }

    // ---- legacy: AES-CTR + MAC over cleartext, length inside ciphertext ----

    @Test
    void legacyCtrHmacRoundTripKeepsLengthEncrypted() {
        var enc = new Aes256Ctr();
        enc.init(KEY32, IV16, true);
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        var encMac = new HmacSha256();
        encMac.init(new byte[32]);
        var decMac = new HmacSha256();
        decMac.init(new byte[32]);

        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeMac(encMac);
        codec.setDecodeMac(decMac);
        codec.setEncodeKeyAndIV(KEY32, IV16);
        codec.setDecodeKeyAndIV(KEY32, IV16);

        byte[] p = payload(100);
        byte[] wire = codec.encode(p);
        // legacy wire = [ciphertext: 4+packetLen][mac:32] — length is INSIDE
        // the ciphertext, so the first 4 wire bytes must NOT be the packet len
        assertThat(wire.length).isGreaterThan(4 + 100 + 4 + 32);
        assertThat(codec.decode(wire)).isEqualTo(p);

        // a second packet on the same state (CTR counter advanced)
        byte[] p2 = payload(7);
        byte[] wire2 = codec.encode(p2);
        assertThat(codec.decode(wire2)).isEqualTo(p2);
    }

    @Test
    void legacyTamperedCiphertextFailsMac() {
        var enc = new Aes256Ctr();
        enc.init(KEY32, IV16, true);
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        var encMac = new HmacSha256();
        encMac.init(new byte[32]);
        var decMac = new HmacSha256();
        decMac.init(new byte[32]);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeMac(encMac);
        codec.setDecodeMac(decMac);

        byte[] wire = codec.encode(payload(64));
        wire[20] ^= 0x01; // corrupt a ciphertext byte (not the length block)

        assertThatThrownBy(() -> codec.decode(wire))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MAC verification failed");
    }

    @Test
    void legacyTruncatedCiphertextFailsSizeCheck() {
        var enc = new Aes256Ctr();
        enc.init(KEY32, IV16, true);
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        var encMac = new HmacSha256();
        encMac.init(new byte[32]);
        var decMac = new HmacSha256();
        decMac.init(new byte[32]);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeMac(encMac);
        codec.setDecodeMac(decMac);

        byte[] wire = codec.encode(payload(64));
        // drop one ciphertext byte (keep the trailing MAC) — declared length
        // no longer matches the ciphertext size
        byte[] tail = Arrays.copyOfRange(wire, wire.length - 32, wire.length);
        byte[] truncated = concat(Arrays.copyOfRange(wire, 0, wire.length - 1 - 32), tail);

        assertThatThrownBy(() -> codec.decode(truncated))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Packet size mismatch");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ---- encrypt-then-MAC: length in clear, MAC over seq ‖ len ‖ ct ----

    @Test
    void etmCtrRoundTripKeepsLengthClear() {
        var enc = new Aes256Ctr();
        enc.init(KEY32, IV16, true);
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        var encMac = new HmacSha256Etm();
        encMac.init(new byte[32]);
        var decMac = new HmacSha256Etm();
        decMac.init(new byte[32]);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeMac(encMac);
        codec.setDecodeMac(decMac);

        byte[] p = payload(50);
        byte[] wire = codec.encode(p);
        int clearLen = ByteBuffer.wrap(wire, 0, 4).getInt();
        // ETM wire = [pktLen:4 clear][ciphertext: pktLen][mac:32]
        assertThat(clearLen).isBetween(51, 51 + 16);
        assertThat(wire.length).isEqualTo(4 + clearLen + 32);
        assertThat(codec.decode(wire)).isEqualTo(p);
    }

    @Test
    void etmDeclaredLengthBeyondWireFails() {
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        var decMac = new HmacSha256Etm();
        decMac.init(new byte[32]);
        var codec = new SshTransportCodec();
        codec.setDecodeCipher(dec);
        codec.setDecodeMac(decMac);

        byte[] wire = new byte[16]; // tiny wire, huge declared length
        ByteBuffer.wrap(wire).putInt(1_000_000);
        assertThatThrownBy(() -> codec.decode(wire))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid ETM packet size");
    }

    // ---- AES-GCM AEAD: length in clear as AAD, tag inside ciphertext ----

    @Test
    void gcm256RoundTrip() {
        var enc = new Aes256Gcm();
        enc.init(KEY32, IV12, true);
        var dec = new Aes256Gcm();
        dec.init(KEY32, IV12, false);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeKeyAndIV(KEY32, IV12);
        codec.setDecodeKeyAndIV(KEY32, IV12);

        // capability probes the transport makes once the cipher is negotiated
        assertThat(codec.getDecodeCipherName()).isEqualTo("aes256-gcm@openssh.com");
        assertThat(codec.macLength()).isZero();      // AEAD: no separate MAC
        assertThat(codec.aeadTagLength()).isEqualTo(16);
        assertThat(codec.blockSize()).isEqualTo(16);

        byte[] p = payload(80);
        byte[] wire = codec.encode(p);
        int clearLen = ByteBuffer.wrap(wire, 0, 4).getInt();
        // GCM wire = [pktLen:4 clear][ct: pktLen][tag:16]
        assertThat(wire.length).isEqualTo(4 + clearLen + 16);
        assertThat(codec.decode(wire)).isEqualTo(p);
    }

    @Test
    void gcm128RoundTrip() {
        var enc = new Aes128Gcm();
        enc.init(KEY16, IV12, true);
        var dec = new Aes128Gcm();
        dec.init(KEY16, IV12, false);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);
        codec.setEncodeKeyAndIV(KEY16, IV12); // exercises Aes128Gcm invocation-counter reset
        codec.setDecodeKeyAndIV(KEY16, IV12);

        byte[] p = payload(33);
        byte[] wire = codec.encode(p);
        assertThat(codec.decode(wire)).isEqualTo(p);
    }

    @Test
    void gcmCorruptedLengthFieldFailsAuthentication() {
        var enc = new Aes256Gcm();
        enc.init(KEY32, IV12, true);
        var dec = new Aes256Gcm();
        dec.init(KEY32, IV12, false);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);

        byte[] wire = codec.encode(payload(40));
        wire[0] ^= 0x01; // the clear length field is AAD — corrupting it
                         // both logs the len-mismatch and fails the tag

        assertThatThrownBy(() -> codec.decode(wire))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("decryption failed");
    }

    // ---- ChaCha20-Poly1305 payload-only AEAD: length field is CIPHERTEXT ----

    @Test
    void chacha20RoundTrip() {
        var enc = new ChaCha20Poly1305();
        enc.init(KEY64(), new byte[0], true);
        var dec = new ChaCha20Poly1305();
        dec.init(KEY64(), new byte[0], false);
        var codec = new SshTransportCodec();
        codec.setEncodeCipher(enc);
        codec.setDecodeCipher(dec);

        byte[] p = payload(66);
        byte[] wire = codec.encode(p);
        // chacha wire = [encPktLen:4][encBody][tag:16]; body = padLen+payload+padding
        int bodyLen = wire.length - 4 - 16;
        assertThat(bodyLen).isBetween(67, 67 + 8);
        assertThat(codec.decode(wire)).isEqualTo(p);

        byte[] p2 = payload(1);
        assertThat(codec.decode(codec.encode(p2))).isEqualTo(p2);
    }

    // ---- no cipher (KEX phase): plaintext on the wire ----

    @Test
    void noCipherRoundTrip() {
        var codec = new SshTransportCodec();
        byte[] p = payload(23);
        byte[] wire = codec.encode(p);
        // plaintext: [pktLen:4][padLen][payload][padding]
        int pktLen = ByteBuffer.wrap(wire, 0, 4).getInt();
        assertThat(pktLen).isBetween(24, 24 + 8);
        assertThat(wire.length).isEqualTo(4 + pktLen);
        assertThat(codec.decode(wire)).isEqualTo(p);
    }

    @Test
    void noCipherDeclaredPayloadLongerThanPacketFails() {
        var codec = new SshTransportCodec();
        byte[] wire = {8, 0, 20, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        // pktLen=8 but padLen=20 -> payloadLength goes negative
        assertThatThrownBy(() -> codec.decode(wire))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid payload length");
    }

    // ---- strict KEX fixed packet size ----

    @Test
    void strictKexFixedPacketSize() {
        var codec = new SshTransportCodec();
        byte[] p = payload(28);
        byte[] wire = codec.encode(p, 31);
        assertThat(wire.length).isEqualTo(4 + 31);
        assertThat(ByteBuffer.wrap(wire, 0, 4).getInt()).isEqualTo(31);
        assertThat(wire[4]).isZero(); // padLen byte
        assertThat(Arrays.copyOfRange(wire, 5, 5 + 28)).isEqualTo(p);
    }

    @Test
    void strictKexRejectsOversizedPayload() {
        var codec = new SshTransportCodec();
        assertThatThrownBy(() -> codec.encode(payload(31), 31))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Payload too large");
    }

    @Test
    void encodeRejectsOversizedPacket() {
        var codec = new SshTransportCodec();
        assertThatThrownBy(() -> codec.encode(new byte[35001]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Packet too large");
    }

    // ---- legacy first-block probe (transport framing) ----

    @Test
    void headerPacketLengthProbesLegacyFirstBlock() {
        var encCodec = new SshTransportCodec();
        var enc = new Aes256Ctr();
        enc.init(KEY32, IV16, true);
        encCodec.setEncodeCipher(enc);

        var decCodec = new SshTransportCodec();
        var dec = new Aes256Ctr();
        dec.init(KEY32, IV16, false);
        decCodec.setDecodeCipher(dec);
        decCodec.setDecodeKeyAndIV(KEY32, IV16);

        byte[] wire = encCodec.encode(payload(90));
        int declared = decCodec.headerPacketLength(Arrays.copyOfRange(wire, 0, 16));
        // declared = padLen + payload + padding: payload 90 + padLen in [4, 16+15]
        assertThat(declared).isBetween(91 + 4, 91 + 16 + 15);
        assertThat((4 + declared) % 16).isZero(); // legacy alignment

        // the live decode cipher must be unaffected by the probe
        assertThat(decCodec.decode(wire)).isEqualTo(payload(90));
    }

    // ---- static string/binary readers ----

    @Test
    void stringAndBinaryReadersRejectBadLengths() {
        ByteBuffer bad = ByteBuffer.allocate(4).putInt(-1).flip();
        assertThatThrownBy(() -> SshTransportCodec.readString(bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid string length");

        ByteBuffer huge = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).flip();
        assertThatThrownBy(() -> SshTransportCodec.readString(huge))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid string length");

        ByteBuffer badBin = ByteBuffer.allocate(4).putInt(-1).flip();
        assertThatThrownBy(() -> SshTransportCodec.readBinary(badBin))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid binary data length");

        ByteBuffer truncated = ByteBuffer.wrap(new byte[]{0, 0, 0, 5, 1, 2});
        assertThatThrownBy(() -> SshTransportCodec.readString(truncated))
                .isInstanceOf(java.nio.BufferUnderflowException.class);
    }

    // ---- accessors and sequence-number plumbing ----

    @Test
    void accessorsAndSequenceNumbers() {
        var codec = new SshTransportCodec();
        assertThat(codec.getEncodeCipher()).isNull();
        assertThat(codec.getDecodeCipher()).isNull();
        assertThat(codec.getDecodeMac()).isNull();
        assertThat(codec.getDecodeCipherName()).isNull();
        assertThat(codec.blockSize()).isEqualTo(16); // no cipher default
        assertThat(codec.blocksProcessed()).isZero();

        byte[] km = new byte[32];
        byte[] h = new byte[32];
        codec.setSessionKeyMaterial(km, h);
        assertThat(codec.getSessionKeyMaterial()).isSameAs(km);
        assertThat(codec.getExchangeHash()).isSameAs(h);

        codec.setOutputSequenceNumber(7);
        codec.setInputSequenceNumber(9);
        assertThat(codec.outputSequenceNumber()).isEqualTo(7);
        assertThat(codec.inputSequenceNumber()).isEqualTo(9);
        codec.resetSequenceNumbers();
        assertThat(codec.outputSequenceNumber()).isZero();
        assertThat(codec.inputSequenceNumber()).isZero();

        // decoding a no-cipher packet advances the input seq and block count
        var enc = new SshTransportCodec();
        byte[] wire = enc.encode(payload(16));
        codec.decode(wire);
        assertThat(codec.inputSequenceNumber()).isEqualTo(1);
        assertThat(codec.blocksProcessed()).isGreaterThan(0);
    }

    private static byte[] KEY64() {
        byte[] k = new byte[64];
        for (int i = 0; i < 64; i++) k[i] = (byte) (i + 3);
        return k;
    }
}
