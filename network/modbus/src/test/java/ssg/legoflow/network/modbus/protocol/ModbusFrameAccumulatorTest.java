package ssg.legoflow.network.modbus.protocol;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
/**
 * L2 tests for {@link ModbusFrameAccumulator} (enforce_dpdf Phase 7) —
 * the inbound reassembly the service-branch server handler feeds read
 * chunks into: MBAP framing across chunk boundaries, the pipeline-codec
 * contract (a read may carry zero, one, or several frames), and the
 * malformed-frame behavior the socket branch runs (the connection ends).
 */
class ModbusFrameAccumulatorTest {

    /** Builds a frame's wire bytes: MBAP header + PDU. */
    private static byte[] frameBytes(int txId, int unitId, byte[] pdu) {
        var frame = new ModbusFrame(MbapHeader.request(txId, unitId, pdu.length), pdu);
        return ModbusCodec.encode(frame);
    }

    private static byte[] readCoilsPdu() {
        return new byte[]{0x01, 0x00, 0x00, 0x00, 0x02}; // FC01 addr 0 qty 2
    }

    @Test
    void testSingleFrameInOneChunk() {
        var acc = new ModbusFrameAccumulator();
        var frames = acc.feed(ByteBuffer.wrap(frameBytes(7, 1, readCoilsPdu())));
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0).header().transactionId()).isEqualTo(7);
        assertThat(frames.get(0).header().unitId()).isEqualTo(1);
        assertThat(frames.get(0).pdu()).containsExactly(readCoilsPdu());
        assertThat(acc.bufferedBytes()).isZero();
    }

    @Test
    void testTwoFramesInOneChunk() {
        var acc = new ModbusFrameAccumulator();
        var combined = new byte[frameBytes(1, 1, readCoilsPdu()).length
                + frameBytes(2, 2, readCoilsPdu()).length];
        System.arraycopy(frameBytes(1, 1, readCoilsPdu()), 0, combined, 0, 12);
        System.arraycopy(frameBytes(2, 2, readCoilsPdu()), 0, combined, 12, 12);
        var frames = acc.feed(ByteBuffer.wrap(combined));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).header().transactionId()).isEqualTo(1);
        assertThat(frames.get(1).header().transactionId()).isEqualTo(2);
        assertThat(acc.bufferedBytes()).isZero();
    }

    @Test
    void testFrameSplitAcrossThreeChunks() {
        var bytes = frameBytes(9, 3, new byte[]{0x03, 0x00, 0x01, 0x00, 0x05});
        var acc = new ModbusFrameAccumulator();
        // Header + part of the PDU, then the rest of the same frame.
        var first = acc.feed(ByteBuffer.wrap(bytes, 0, 8));
        assertThat(first).isEmpty();
        assertThat(acc.bufferedBytes()).isEqualTo(8);

        var second = acc.feed(ByteBuffer.wrap(bytes, 8, bytes.length - 8));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).header().transactionId()).isEqualTo(9);
        assertThat(acc.bufferedBytes()).isZero();
    }

    @Test
    void testPartialFrameStaysBufferedUntilComplete() {
        var bytes = frameBytes(4, 1, readCoilsPdu());
        var acc = new ModbusFrameAccumulator();
        var half = new byte[bytes.length / 2];
        System.arraycopy(bytes, 0, half, 0, half.length);
        assertThat(acc.feed(ByteBuffer.wrap(half))).isEmpty();
        var rest = new byte[bytes.length - half.length];
        System.arraycopy(bytes, half.length, rest, 0, rest.length);
        var frames = acc.feed(ByteBuffer.wrap(rest));
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0).header().transactionId()).isEqualTo(4);
    }

    @Test
    void testEmptyChunkYieldsNoFrames() {
        var acc = new ModbusFrameAccumulator();
        assertThat(acc.feed(ByteBuffer.allocate(0))).isEmpty();
        assertThat(acc.feed(null)).isEmpty();
    }

    @Test
    void testMalformedProtocolIdThrowsAndClears() {
        var bytes = frameBytes(5, 1, readCoilsPdu());
        bytes[2] = 0x01; // protocol ID 0x0100 — not Modbus TCP
        var acc = new ModbusFrameAccumulator();
        assertThatThrownBy(() -> acc.feed(ByteBuffer.wrap(bytes)))
                .isInstanceOf(ModbusException.class)
                .hasMessageContaining("protocol ID");
        assertThat(acc.bufferedBytes()).isZero();
    }

    @Test
    void testNonPositivePduLengthThrowsAndClears() {
        // length field = 1 → PDU length 0 (unit ID only).
        var bytes = new byte[]{0x00, 0x06, 0x00, 0x00, 0x00, 0x01, 0x01};
        var acc = new ModbusFrameAccumulator();
        assertThatThrownBy(() -> acc.feed(ByteBuffer.wrap(bytes)))
                .isInstanceOf(ModbusException.class)
                .hasMessageContaining("PDU length");
        assertThat(acc.bufferedBytes()).isZero();
    }

    @Test
    void testFramesRoundTripThroughEncoder() {
        // encode → accumulate → decode → encode must be the identity.
        var original = frameBytes(11, 2, new byte[]{0x06, 0x00, 0x0A, 0x01, 0x02});
        var acc = new ModbusFrameAccumulator();
        List<ModbusFrame> frames = acc.feed(ByteBuffer.wrap(original));
        assertThat(frames).hasSize(1);
        assertThat(ModbusCodec.encode(frames.get(0))).isEqualTo(original);
    }
}
