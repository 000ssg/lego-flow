package ssg.legoflow.messaging.amqp.types;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ssg.legoflow.messaging.amqp.common.AmqpException;

/**
 * TypeCodec coverage for the large (>255-byte) forms, non-empty composite
 * encoding paths, array shared-constructor encoding, and the decode branches
 * the round-trip-only tests never reach.
 *
 * <p>Wire-format notes (AMQP 1.0 §2.4): list/map/array sizes above 255 use
 * the 0xD0/0xD1/0xF0 large constructors with a uint32 size+count; array
 * elements share the FIRST element's constructor byte and carry no per-element
 * constructor of their own.
 */
class TypeCodecLargeFormsTest {

    // ---- large variable-width forms ----

    @Test
    void largeSymbolRoundTrip() {
        var original = new AmqpType.Symbol("s".repeat(300));
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.SYMBOL_LARGE);
        buf.rewind();
        assertThat(TypeCodec.decode(buf)).isEqualTo(original);
    }

    @Test
    void largeStringRoundTrip() {
        var original = new AmqpType.AmqpString("a".repeat(300));
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.STRING_LARGE);
        buf.rewind();
        assertThat(TypeCodec.decode(buf)).isEqualTo(original);
    }

    @Test
    void largeBinaryRoundTrip() {
        var original = new AmqpType.Binary(new byte[300]);
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.BINARY_LARGE);
        buf.rewind();
        assertThat(TypeCodec.decode(buf)).isEqualTo(original);
    }

    // ---- large composites ----

    @Test
    void largeListRoundTrip() {
        // 300 smalluint elements: body 600 bytes, count 300 > 255 -> LIST_LARGE
        var elements = new java.util.ArrayList<AmqpType>();
        for (int i = 0; i < 300; i++) elements.add(new AmqpType.UInt(i % 256));
        var original = new AmqpType.AmqpList(elements);
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.LIST_LARGE);
        buf.rewind();
        var decoded = TypeCodec.decode(buf);
        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void largeMapRoundTrip() {
        // 100 string/string entries: body 100 * (3 + 3) = 600 bytes -> MAP_LARGE
        var entries = new LinkedHashMap<AmqpType, AmqpType>();
        for (int i = 0; i < 100; i++) {
            entries.put(new AmqpType.AmqpString("k" + i), new AmqpType.AmqpString("v" + i));
        }
        var original = new AmqpType.AmqpMap(entries);
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.MAP_LARGE);
        buf.rewind();
        var decoded = (AmqpType.AmqpMap) TypeCodec.decode(buf);
        assertThat(decoded.entries()).hasSize(100);
        assertThat(decoded.entries()).contains(
                Map.entry(new AmqpType.AmqpString("k5"), new AmqpType.AmqpString("v5")),
                Map.entry(new AmqpType.AmqpString("k99"), new AmqpType.AmqpString("v99")));
    }

    @Test
    void largeArrayRoundTrip() {
        // 200 int elements: shared INT constructor, body 1 + 800 -> ARRAY_LARGE
        var elements = new java.util.ArrayList<AmqpType>();
        for (int i = 0; i < 200; i++) elements.add(new AmqpType.Int(i));
        var original = new AmqpType.AmqpArray(elements);
        var buf = TypeCodec.encode(original);
        assertThat(buf.get(0)).isEqualTo(TypeCodec.ARRAY_LARGE);
        buf.rewind();
        assertThat(TypeCodec.decode(buf)).isEqualTo(original);
    }

    // ---- array shared-constructor encoding: every element type ----
    //
    // A single-element array per type exercises encodeValueOnly (value-only
    // form), constructorByteFor (shared constructor choice), and
    // decodeArrayElement (value-only decode) for that type at once.

    private static void assertArrayRoundTrip(AmqpType element) {
        var original = new AmqpType.AmqpArray(List.of(element));
        var buf = TypeCodec.encode(original);
        buf.rewind();
        assertThat(TypeCodec.decode(buf)).isEqualTo(original);
    }

    @Test
    void arrayOfNull() { assertArrayRoundTrip(new AmqpType.Null()); }

    @Test
    void arrayOfBool() { assertArrayRoundTrip(new AmqpType.Bool(true)); }

    @Test
    void arrayOfUByte() { assertArrayRoundTrip(new AmqpType.UByte((short) 200)); }

    @Test
    void arrayOfUShort() { assertArrayRoundTrip(new AmqpType.UShort(60000)); }

    @Test
    void arrayOfUInt() { assertArrayRoundTrip(new AmqpType.UInt(70000)); }

    @Test
    void arrayOfULong() { assertArrayRoundTrip(new AmqpType.ULong(10_000_000_000L)); }

    @Test
    void arrayOfByte() { assertArrayRoundTrip(new AmqpType.Byte((byte) -7)); }

    @Test
    void arrayOfShort() { assertArrayRoundTrip(new AmqpType.Short((short) -30000)); }

    @Test
    void arrayOfInt() { assertArrayRoundTrip(new AmqpType.Int(-500000)); }

    @Test
    void arrayOfLong() { assertArrayRoundTrip(new AmqpType.Long(-9_000_000_000L)); }

    @Test
    void arrayOfFloat() { assertArrayRoundTrip(new AmqpType.Float(1.5f)); }

    @Test
    void arrayOfDouble() { assertArrayRoundTrip(new AmqpType.Double(2.25)); }

    @Test
    void arrayOfChar() { assertArrayRoundTrip(new AmqpType.Char('z')); }

    @Test
    void arrayOfTimestamp() { assertArrayRoundTrip(new AmqpType.Timestamp(1700000000123L)); }

    @Test
    void arrayOfUuid() {
        assertArrayRoundTrip(new AmqpType.Uuid(UUID.fromString("550e8400-e29b-41d4-a716-446655440000")));
    }

    @Test
    void arrayOfBinarySmall() { assertArrayRoundTrip(new AmqpType.Binary(new byte[]{1, 2, 3})); }

    @Test
    void arrayOfBinaryLarge() { assertArrayRoundTrip(new AmqpType.Binary(new byte[300])); }

    @Test
    void arrayOfStringSmall() { assertArrayRoundTrip(new AmqpType.AmqpString("short")); }

    @Test
    void arrayOfStringLarge() { assertArrayRoundTrip(new AmqpType.AmqpString("a".repeat(300))); }

    @Test
    void arrayOfSymbolSmall() { assertArrayRoundTrip(new AmqpType.Symbol("sym")); }

    @Test
    void arrayOfSymbolLarge() { assertArrayRoundTrip(new AmqpType.Symbol("y".repeat(300))); }

    // ---- composite elements: encodable, not array-decodable ----

    private static void assertCompositeArrayEncodesButDecodeRejects(AmqpType composite) {
        var buf = TypeCodec.encode(new AmqpType.AmqpArray(List.of(composite)));
        assertThat(buf.remaining()).isGreaterThan(3);
        buf.rewind();
        // decodeArrayElement has no composite arms — the codec throws rather
        // than silently misparsing (documented limitation, not a silent no-op)
        assertThatThrownBy(() -> TypeCodec.decode(buf)).isInstanceOf(AmqpException.class);
    }

    @Test
    void arrayOfListComposite() {
        assertCompositeArrayEncodesButDecodeRejects(
                new AmqpType.AmqpList(List.of(new AmqpType.Int(1))));
    }

    @Test
    void arrayOfEmptyListComposite() {
        assertCompositeArrayEncodesButDecodeRejects(new AmqpType.AmqpList(List.of()));
    }

    @Test
    void arrayOfMapComposite() {
        assertCompositeArrayEncodesButDecodeRejects(
                new AmqpType.AmqpMap(Map.of(new AmqpType.AmqpString("k"), new AmqpType.Int(1))));
    }

    @Test
    void arrayOfArrayComposite() {
        assertCompositeArrayEncodesButDecodeRejects(
                new AmqpType.AmqpArray(List.of(new AmqpType.Int(1))));
    }

    @Test
    void arrayOfDescribedComposite() {
        assertCompositeArrayEncodesButDecodeRejects(
                new AmqpType.Described(new AmqpType.Uuid(UUID.randomUUID()), new AmqpType.Int(1)));
    }

    // ---- hand-crafted decode branches ----

    @Test
    void decodeBooleanConstructorByte() {
        // 0x56 BOOLEAN with a 0/1 value byte (vs the 0x41/0x42 compact forms)
        assertThat(TypeCodec.decode(ByteBuffer.wrap(new byte[]{TypeCodec.BOOLEAN, 1})))
                .isEqualTo(new AmqpType.Bool(true));
        assertThat(TypeCodec.decode(ByteBuffer.wrap(new byte[]{TypeCodec.BOOLEAN, 0})))
                .isEqualTo(new AmqpType.Bool(false));
    }

    @Test
    void decodeListSmallZeroCount() {
        // LIST_SMALL with count 0 (size = 1 for the count byte alone)
        var buf = ByteBuffer.wrap(new byte[]{TypeCodec.LIST_SMALL, 1, 0});
        assertThat(TypeCodec.decode(buf)).isEqualTo(new AmqpType.AmqpList(List.of()));
    }

    @Test
    void decodeArrayWithUnsupportedElementConstructorThrows() {
        // ARRAY_SMALL claiming a smalluint shared constructor — decodeArrayElement
        // only supports fixed-width constructors, so this must throw
        var buf = ByteBuffer.wrap(new byte[]{
                TypeCodec.ARRAY_SMALL, 2, 1, TypeCodec.UINT_SMALL});
        assertThatThrownBy(() -> TypeCodec.decode(buf))
                .isInstanceOf(AmqpException.class)
                .hasMessageContaining("Unsupported array element constructor");
    }

    // ---- utility extractors: rejection paths ----

    @Test
    void toLongRejectsNonNumeric() {
        assertThatThrownBy(() -> TypeCodec.toLong(new AmqpType.Bool(true)))
                .isInstanceOf(AmqpException.class)
                .hasMessageContaining("Expected numeric type");
    }

    @Test
    void toBooleanRejectsNonBoolean() {
        assertThatThrownBy(() -> TypeCodec.toBoolean(new AmqpType.Int(1)))
                .isInstanceOf(AmqpException.class)
                .hasMessageContaining("Expected boolean");
    }

    @Test
    void estimateSizeCoversLargeForms() {
        // the estimate drives BufferPool allocation for every encode
        assertThat(TypeCodec.estimateSize(new AmqpType.AmqpString("a".repeat(300)))).isGreaterThan(300);
        assertThat(TypeCodec.estimateSize(new AmqpType.AmqpList(
                List.of(new AmqpType.UInt(1), new AmqpType.UInt(2))))).isGreaterThan(6);
        assertThat(TypeCodec.estimateSize(new AmqpType.AmqpMap(Map.of(
                new AmqpType.AmqpString("k"), new AmqpType.Int(1))))).isGreaterThan(8);
        assertThat(TypeCodec.estimateSize(new AmqpType.AmqpArray(
                List.of(new AmqpType.Int(1))))).isGreaterThan(6);
        assertThat(TypeCodec.estimateSize(new AmqpType.Described(
                new AmqpType.AmqpString("d"), new AmqpType.Int(1)))).isGreaterThan(8);
    }
}
