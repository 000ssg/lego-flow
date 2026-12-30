package ssg.legoflow.http3.qpack;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Golden-vector test against RFC 9204 Appendix B (Encoding and Decoding
 * Examples): the spec's B.1-B.5 exchange with its exact wire bytes, run
 * through the encoder and decoder in both directions. The byte sequences
 * come from the pinned spec text (doc/specs/rfc9204.txt), not from this
 * codebase — a round-trip alone would not catch a wire-layout error.
 *
 * <p>The spec's examples encode strings plainly; where lego would
 * legitimately pick the shorter Huffman form, the encoder's Huffman is
 * disabled so the assertion pins the spec bytes exactly.
 */
class QpackRfc9204AppendixBTest {

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (var part : parts) {
            total += part.length;
        }
        byte[] out = new byte[total];
        int off = 0;
        for (var part : parts) {
            System.arraycopy(part, 0, out, off, part.length);
            off += part.length;
        }
        return out;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /** B.1 — literal field line with a static name reference. */
    @Test
    void b1LiteralFieldLineWithStaticNameReference() {
        var section = concat(
                bytes(0x00, 0x00),          // Required Insert Count = 0, Base = 0
                bytes(0x51, 0x0b),          // literal w/ name ref, static index 1 (:path)
                ascii("/index.html"));      // plain value, length 11

        var headers = new QpackDecoder().decode(ByteBuffer.wrap(section));
        assertThat(headers).hasSize(1);
        assertThat(headers.getFirst().getKey()).isEqualTo(":path");
        assertThat(headers.getFirst().getValue()).isEqualTo("/index.html");

        // Encoder side: the same field line from a header list (the spec
        // encodes the value plainly; Huffman would be shorter here).
        var encoder = new QpackEncoder();
        encoder.setUseHuffman(false);
        var encoded = encoder.encodeHeaderList(":path", "/index.html");
        assertThat(encoded.array()).isEqualTo(section);
    }

    /** B.2 — capacity change, insert with name reference, post-base section. */
    @Test
    void b2SetCapacityInsertAndPostBaseSection() {
        var encoder = new QpackEncoder();
        encoder.setUseHuffman(false); // the spec encodes the values plainly
        var decoder = new QpackDecoder(220); // the decoder's own max capacity

        // Encoder instructions, exact spec bytes.
        var setCapacity = encoder.encodeSetDynamicTableCapacity(220);
        assertThat(setCapacity.array()).isEqualTo(bytes(0x3f, 0xbd, 0x01));
        var insertAuthority = encoder.encodeInsertWithStaticNameReference(0, "www.example.com");
        assertThat(insertAuthority.array()).isEqualTo(
                concat(bytes(0xc0, 0x0f), ascii("www.example.com")));
        var insertPath = encoder.encodeInsertWithStaticNameReference(1, "/sample/path");
        assertThat(insertPath.array()).isEqualTo(
                concat(bytes(0xc1, 0x0c), ascii("/sample/path")));

        var instructions = concat(setCapacity.array(), insertAuthority.array(), insertPath.array());
        decoder.processEncoderInstructions(ByteBuffer.wrap(instructions));
        assertThat(decoder.getDynamicTable().size()).isEqualTo(2);

        // Section on stream 4: Required Insert Count = 2, Base = 0,
        // two Indexed Field Lines with post-base indices 0 and 1.
        var section = bytes(0x03, 0x81, 0x10, 0x11);
        var headers = decoder.decode(ByteBuffer.wrap(section));
        assertThat(headers).hasSize(2);
        assertThat(headers.get(0).getKey()).isEqualTo(":authority");
        assertThat(headers.get(0).getValue()).isEqualTo("www.example.com");
        assertThat(headers.get(1).getKey()).isEqualTo(":path");
        assertThat(headers.get(1).getValue()).isEqualTo("/sample/path");

        // The decoder acknowledges stream 4: 84 = 1 + stream id 4.
        assertThat(decoder.encodeSectionAcknowledgment(4).array()).isEqualTo(bytes(0x84));
    }

    /** B.3 — insert with literal name (the fixed instruction layout). */
    @Test
    void b3InsertWithLiteralName() {
        var encoder = new QpackEncoder();
        encoder.setUseHuffman(false); // the spec encodes name/value plainly
        var decoder = new QpackDecoder(220);
        decoder.getDynamicTable().insert(":authority", "www.example.com");
        decoder.getDynamicTable().insert(":path", "/sample/path");

        var instruction = encoder.encodeInsertWithLiteralName("custom-key", "custom-value");
        assertThat(instruction.array()).isEqualTo(
                concat(bytes(0x4a), ascii("custom-key"), bytes(0x0c), ascii("custom-value")));

        decoder.processEncoderInstructions(instruction);
        assertThat(decoder.getDynamicTable().findEntry("custom-key", "custom-value")).isEqualTo(0);

        // The decoder confirms receipt: Insert Count Increment 1.
        assertThat(decoder.encodeInsertCountIncrement(1).array()).isEqualTo(bytes(0x01));
    }

    /** B.4 — duplicate instruction, section with dynamic references, cancellation. */
    @Test
    void b4DuplicateDynamicSectionAndCancellation() {
        var encoder = new QpackEncoder();
        encoder.setUseHuffman(false);
        var decoder = new QpackDecoder(220);
        // B.2 + B.3 state, as spec bytes (decoder) and API calls (encoder).
        var state = concat(
                bytes(0x3f, 0xbd, 0x01),
                bytes(0xc0, 0x0f), ascii("www.example.com"),
                bytes(0xc1, 0x0c), ascii("/sample/path"),
                bytes(0x4a), ascii("custom-key"), bytes(0x0c), ascii("custom-value"));
        decoder.processEncoderInstructions(ByteBuffer.wrap(state));
        assertThat(decoder.getDynamicTable().size()).isEqualTo(3);
        encoder.encodeSetDynamicTableCapacity(220);
        encoder.encodeInsertWithStaticNameReference(0, "www.example.com");
        encoder.encodeInsertWithStaticNameReference(1, "/sample/path");
        encoder.encodeInsertWithLiteralName("custom-key", "custom-value");

        // Duplicate relative index 2 (= absolute 0, :authority).
        assertThat(encoder.encodeDuplicate(2).array()).isEqualTo(bytes(0x02));
        decoder.processEncoderInstructions(ByteBuffer.wrap(bytes(0x02)));
        assertThat(decoder.getDynamicTable().size()).isEqualTo(4);

        // Section on stream 8: Required Insert Count = 4, Base = 4;
        // dynamic 0 (the duplicate), static 1 (:path /), dynamic 1 (custom-key).
        var section = bytes(0x05, 0x00, 0x80, 0xc1, 0x81);
        var headers = decoder.decode(ByteBuffer.wrap(section));
        assertThat(headers).hasSize(3);
        assertThat(headers.get(0)).satisfies(h -> {
            assertThat(h.getKey()).isEqualTo(":authority");
            assertThat(h.getValue()).isEqualTo("www.example.com");
        });
        assertThat(headers.get(1)).satisfies(h -> {
            assertThat(h.getKey()).isEqualTo(":path");
            assertThat(h.getValue()).isEqualTo("/");
        });
        assertThat(headers.get(2)).satisfies(h -> {
            assertThat(h.getKey()).isEqualTo("custom-key");
            assertThat(h.getValue()).isEqualTo("custom-value");
        });

        // The decoder cancels stream 8 before processing it: 48 = 01 + id 8.
        assertThat(decoder.encodeStreamCancellation(8).array()).isEqualTo(bytes(0x48));
    }

    /** B.5 — insert with a dynamic name reference and eviction. */
    @Test
    void b5InsertWithDynamicNameReferenceAndEviction() {
        var encoder = new QpackEncoder();
        encoder.setUseHuffman(false); // the spec encodes the value plainly
        var decoder = new QpackDecoder(220);
        // B.2 + B.3 + B.4(duplicate) state, as spec bytes.
        var state = concat(
                bytes(0x3f, 0xbd, 0x01),
                bytes(0xc0, 0x0f), ascii("www.example.com"),
                bytes(0xc1, 0x0c), ascii("/sample/path"),
                bytes(0x4a), ascii("custom-key"), bytes(0x0c), ascii("custom-value"),
                bytes(0x02));
        decoder.processEncoderInstructions(ByteBuffer.wrap(state));
        assertThat(decoder.getDynamicTable().size()).isEqualTo(4);
        encoder.encodeSetDynamicTableCapacity(220);
        encoder.encodeInsertWithStaticNameReference(0, "www.example.com");
        encoder.encodeInsertWithStaticNameReference(1, "/sample/path");
        encoder.encodeInsertWithLiteralName("custom-key", "custom-value");
        encoder.encodeDuplicate(2);

        // Insert with name reference: dynamic relative index 1 (custom-key),
        // value 13 bytes "custom-value2". Evicts the oldest entry (capacity 220).
        var instruction = encoder.encodeInsertWithDynamicNameReference(1, "custom-value2");
        assertThat(instruction.array()).isEqualTo(
                concat(bytes(0x81, 0x0d), ascii("custom-value2")));

        decoder.processEncoderInstructions(instruction);
        assertThat(decoder.getDynamicTable().size()).isEqualTo(4); // oldest evicted
        assertThat(decoder.getDynamicTable().findEntry("custom-key", "custom-value2")).isEqualTo(0);
    }

    /** The live probe shape: literal-name field line with Huffman strings. */
    @Test
    void liveShapeLiteralNameFieldLine() {
        // x-interop-probe: lego-h3-aioquic-interop — the shape that failed live
        // interop (server QPACK_DECOMPRESSION_FAILED) before the §4.5.6 fix:
        // first byte 0x2f = N=0, H=1, 3-bit name length prefix 7 + continuation 4 = 11.
        var section = bytes(0x00, 0x00,
                0x2f, 0x04,
                (byte) 0xf2, 0xb1, (byte) 0xaa, 0x49, 0x6c, 0x3d, 0x6b, 0x57, 0x61, (byte) 0xe3, 0x2f,
                (byte) 0x90,
                0xa0, 0xb3, 0x1d, 0x69, (byte) 0xd9, 0x58, 0x66, 0x3f, 0x6b, 0x4c, 0x45, (byte) 0x8d,
                0x52, 0x4b, 0x61, (byte) 0xeb);
        var headers = new QpackDecoder().decode(ByteBuffer.wrap(section));
        assertThat(headers).hasSize(1);
        assertThat(headers.getFirst().getKey()).isEqualTo("x-interop-probe");
        assertThat(headers.getFirst().getValue()).isEqualTo("lego-h3-aioquic-interop");
    }
}
