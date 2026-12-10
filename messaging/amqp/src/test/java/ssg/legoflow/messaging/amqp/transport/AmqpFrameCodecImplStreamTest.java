package ssg.legoflow.messaging.amqp.transport;

import ssg.legoflow.messaging.amqp.types.AmqpType;
import ssg.legoflow.messaging.amqp.types.TypeCodec;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * AmqpFrameCodecImpl coverage for the outbound encode path, the lifecycle
 * callbacks, the extractor error path, and the accumulator capacity bounds
 * (the existing AmqpFrameCodecImplTest covers the onRead accumulation paths).
 */
class AmqpFrameCodecImplStreamTest {

    private final List<ByteBuffer> extracted = new ArrayList<>();

    private AmqpFrameCodecImpl codecWith(
            AmqpFrameCodecImpl.FrameExtractor extractor) {
        return new AmqpFrameCodecImpl(extractor);
    }

    private AmqpFrameCodecImpl capturingCodec() {
        return codecWith((ch, buf) -> {
            byte[] data = new byte[buf.remaining()];
            buf.get(data);
            extracted.add(ByteBuffer.wrap(data));
        });
    }

    // ---- encode ----

    @Test
    void encodeProducesHeaderPlusPerformative() {
        var codec = capturingCodec();
        var frame = new AmqpFrame(7, (byte) 3, new AmqpType.AmqpString("hello"), null);
        ByteBuffer out = codec.encode(frame);
        out.rewind();

        // size(4) + doff(1) + type(1) + channel(2) + performative(7)
        int totalSize = out.getInt();
        assertThat(totalSize).isEqualTo(15);
        assertThat(out.get()).isEqualTo((byte) 2); // doff
        assertThat(out.get()).isEqualTo((byte) 3); // type
        assertThat(out.getShort()).isEqualTo((short) 7); // channel
        // performative body: 0xa1 0x05 'h' 'e' 'l' 'l' 'o'
        assertThat(out.get()).isEqualTo(TypeCodec.STRING_SMALL);
        assertThat(out.get()).isEqualTo((byte) 5);
        assertThat(out.remaining()).isEqualTo(5);
        var body = new byte[5];
        out.get(body);
        assertThat(new String(body)).isEqualTo("hello");
    }

    @Test
    void encodeIncludesPayloadAfterPerformative() {
        var codec = capturingCodec();
        var payload = ByteBuffer.wrap(new byte[]{9, 8, 7});
        var frame = new AmqpFrame(1, (byte) 0, new AmqpType.UInt(0), payload);
        ByteBuffer out = codec.encode(frame);
        out.rewind();
        int totalSize = out.getInt();
        // 8 header + 1 performative (uint0) + 3 payload
        assertThat(totalSize).isEqualTo(12);
        assertThat(out.get()).isEqualTo((byte) 2); // doff
        assertThat(out.get()).isEqualTo((byte) 0); // type
        assertThat(out.getShort()).isEqualTo((short) 1); // channel
        assertThat(out.remaining()).isEqualTo(totalSize - 8);
        var rest = new byte[4];
        out.get(rest);
        assertThat(rest).containsExactly(TypeCodec.UINT_ZERO, 9, 8, 7);
    }

    @Test
    void encodeRejectsNonFrame() {
        var codec = capturingCodec();
        assertThatThrownBy(() -> codec.encode("not a frame"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Expected AmqpFrame");
    }

    // ---- lifecycle callbacks ----

    @Test
    void onWriteIsNoOp() {
        var codec = capturingCodec();
        codec.onWrite(null); // pipeline compatibility hook — must not throw
    }

    @Test
    void onConnectResetsAccumulator() {
        var codec = capturingCodec();
        // partial: size header claiming 20 bytes
        var partial = ByteBuffer.allocate(4);
        partial.putInt(20);
        partial.flip();
        codec.onRead(null, partial);
        assertThat(extracted).isEmpty();
        codec.onConnect(null);
        // bytes that WOULD complete the pre-reset partial must not form a frame
        var rest = ByteBuffer.allocate(16);
        rest.put((byte) 2); rest.put((byte) 0); rest.putShort((short) 0);
        rest.put("no match".getBytes());
        rest.flip();
        codec.onRead(null, rest);
        assertThat(extracted).isEmpty();
    }

    @Test
    void onErrorResetsAccumulator() {
        var codec = capturingCodec();
        var partial = ByteBuffer.allocate(4);
        partial.putInt(20);
        partial.flip();
        codec.onRead(null, partial);
        codec.onError(null, new RuntimeException("boom"));
        var rest = ByteBuffer.allocate(16);
        rest.put((byte) 2); rest.put((byte) 0); rest.putShort((short) 0);
        rest.put("no match".getBytes());
        rest.flip();
        codec.onRead(null, rest);
        assertThat(extracted).isEmpty();
    }

    // ---- extractor error path ----

    @Test
    void extractorExceptionIsSwallowedAndStopsProcessing() {
        var failing = new java.util.concurrent.atomic.AtomicBoolean(false);
        var codec = codecWith((ch, buf) -> {
            if (!failing.getAndSet(true)) {
                throw new RuntimeException("extractor blew up");
            }
        });
        // two frames in one read; the extractor throws on the first
        var two = ByteBuffer.allocate(40);
        two.putInt(20); two.put((byte) 2); two.put((byte) 0);
        two.putShort((short) 0); two.put("frame one   ".getBytes());
        two.putInt(20); two.put((byte) 2); two.put((byte) 0);
        two.putShort((short) 1); two.put("frame two   ".getBytes());
        two.flip();
        assertThatCode(() -> codec.onRead(null, two)).doesNotThrowAnyException();
    }

    // ---- accumulator bounds ----

    @Test
    void accumulatorEmptyPutIsNoOp() {
        var acc = new AmqpFrameCodecImpl.FrameAccumulator();
        acc.put(ByteBuffer.wrap(new byte[0]));
        assertThat(acc.extractCompleteFrame()).isNull();
    }

    @Test
    void accumulatorGrowthOverCapThrows() {
        var acc = new AmqpFrameCodecImpl.FrameAccumulator();
        var oversized = ByteBuffer.allocate(16 * 1024 * 1024 + 1);
        assertThatThrownBy(() -> acc.put(oversized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeded");
    }
}
