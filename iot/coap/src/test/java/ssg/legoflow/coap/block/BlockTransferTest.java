package ssg.legoflow.coap.block;

import org.junit.jupiter.api.*;
import ssg.legoflow.coap.protocol.CoapMessage;
import ssg.legoflow.coap.protocol.CoapType;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.protocol.CoapOption;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
/**
 * Tests for {@link BlockOption} and block transfer covering block option construction,
 * encoding/decoding round trip, size calculations, validation, and edge cases.
 */
class BlockTransferTest {

    @Test
    void testBlockOptionConstruction() {
        BlockOption opt = new BlockOption(0, false, 0);
        assertThat(opt.num()).isZero();
        assertThat(opt.szx()).isZero();
        assertThat(opt.more()).isFalse();
        assertThat(opt.getBlockSize()).isEqualTo(16);

        opt = new BlockOption(5, true, 2);
        assertThat(opt.num()).isEqualTo(5);
        assertThat(opt.szx()).isEqualTo(2);
        assertThat(opt.more()).isTrue();
        assertThat(opt.getBlockSize()).isEqualTo(64);
    }

    @Test
    void testBlockSizeOptions() {
        // szx 0 = 16 bytes, 1 = 32, 2 = 64, 3 = 128, 4 = 256, 5 = 512, 6 = 1024
        assertThat(new BlockOption(0, false, 0).getBlockSize()).isEqualTo(16);
        assertThat(new BlockOption(0, false, 1).getBlockSize()).isEqualTo(32);
        assertThat(new BlockOption(0, false, 2).getBlockSize()).isEqualTo(64);
        assertThat(new BlockOption(0, false, 3).getBlockSize()).isEqualTo(128);
        assertThat(new BlockOption(0, false, 4).getBlockSize()).isEqualTo(256);
        assertThat(new BlockOption(0, false, 5).getBlockSize()).isEqualTo(512);
        assertThat(new BlockOption(0, false, 6).getBlockSize()).isEqualTo(1024);
    }

    @Test
    void testBlockOptionEncodeDecodeRoundTrip() {
        var opt1 = new BlockOption(0, false, 0);
        var decoded1 = BlockOption.decode(opt1.encode());
        assertThat(decoded1).isEqualTo(opt1);

        var opt2 = new BlockOption(5, true, 2);
        var decoded2 = BlockOption.decode(opt2.encode());
        assertThat(decoded2).isEqualTo(opt2);

        var opt3 = new BlockOption(127, true, 6);
        var decoded3 = BlockOption.decode(opt3.encode());
        assertThat(decoded3).isEqualTo(opt3);
    }

    @Test
    void testBlockOptionEncoding() {
        BlockOption opt = new BlockOption(1, true, 2);
        // Encode should produce correct wire format: (1 << 4) | 0x08 | 2 = 0x1A
        byte[] encoded = opt.encode();
        assertThat(encoded).hasSize(1);
        assertThat(encoded[0]).isEqualTo((byte) 0x1A);
    }

    @Test
    void testBlockOptionTwoByteEncoding() {
        // value > 0xFF needs 2 bytes
        BlockOption opt = new BlockOption(200, true, 6);
        byte[] encoded = opt.encode();
        assertThat(encoded).hasSize(2);
        var decoded = BlockOption.decode(encoded);
        assertThat(decoded).isEqualTo(opt);
    }

    @Test
    void testBlockOptionThreeByteEncoding() {
        // value > 0xFFFF needs 3 bytes
        BlockOption opt = new BlockOption(4096, true, 6);
        byte[] encoded = opt.encode();
        assertThat(encoded).hasSize(3);
        var decoded = BlockOption.decode(encoded);
        assertThat(decoded).isEqualTo(opt);
    }

    @Test
    void testBlockOptionZeroValue() {
        BlockOption opt = new BlockOption(0, false, 0);
        byte[] encoded = opt.encode();
        assertThat(encoded).hasSize(1);
        assertThat(encoded[0]).isZero();
    }

    @Test
    void testSzxFromBlockSize() {
        assertThat(BlockOption.szxFromBlockSize(16)).isZero();
        assertThat(BlockOption.szxFromBlockSize(32)).isEqualTo(1);
        assertThat(BlockOption.szxFromBlockSize(64)).isEqualTo(2);
        assertThat(BlockOption.szxFromBlockSize(128)).isEqualTo(3);
        assertThat(BlockOption.szxFromBlockSize(256)).isEqualTo(4);
        assertThat(BlockOption.szxFromBlockSize(512)).isEqualTo(5);
        assertThat(BlockOption.szxFromBlockSize(1024)).isEqualTo(6);
    }

    @Test
    void testSzxFromBlockSizeInvalid() {
        assertThatThrownBy(() -> BlockOption.szxFromBlockSize(8))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlockOption.szxFromBlockSize(17))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlockOption.szxFromBlockSize(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlockOption.szxFromBlockSize(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testBlockOptionValidationNegativeNum() {
        assertThatThrownBy(() -> new BlockOption(-1, false, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testBlockOptionValidationSzxOutOfRange() {
        assertThatThrownBy(() -> new BlockOption(0, false, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BlockOption(0, false, 7))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testDecodeInvalidData() {
        assertThatThrownBy(() -> BlockOption.decode(new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlockOption.decode(new byte[4]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlockOption.decode(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void testBlockOptionMessagePayload() {
        String largeData = "X".repeat(2048);
        var msg = CoapMessage.builder()
                .type(CoapType.CONFIRMABLE)
                .code(CoapCode.GET)
                .messageId(999)
                .payload(largeData.getBytes())
                .build();
        assertThat(msg.payload()).hasSize(2048);
    }

    @Test
    void testBlockOptionRecordEquality() {
        var opt1 = new BlockOption(3, true, 1);
        var opt2 = new BlockOption(3, true, 1);
        var opt3 = new BlockOption(3, false, 1);

        assertThat(opt1).isEqualTo(opt2);
        assertThat(opt1.hashCode()).isEqualTo(opt2.hashCode());
        assertThat(opt1).isNotEqualTo(opt3);
    }

    // ── BlockTransfer utility ──

    private static byte[] payloadOf(int length, char start) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) data[i] = (byte) (start + (i % 26));
        return data;
    }

    @Test
    void testSplitPayloadMultipleBlocks() {
        // 100 bytes at 32-byte blocks → 4 blocks (32+32+32+4), last has more=false
        var blocks = BlockTransfer.splitPayload(payloadOf(100, 'A'), 32);
        assertThat(blocks).hasSize(4);
        assertThat(blocks.get(0).num()).isZero();
        assertThat(blocks.get(0).more()).isTrue();
        assertThat(blocks.get(3).num()).isEqualTo(3);
        assertThat(blocks.get(3).more()).isFalse();
    }

    @Test
    void testSplitPayloadEmpty() {
        var blocks = BlockTransfer.splitPayload(new byte[0], 16);
        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0).num()).isZero();
        assertThat(blocks.get(0).more()).isFalse();
    }

    @Test
    void testGetBlockPayload() {
        byte[] full = payloadOf(100, 'A');
        // middle block (block 1 of 32 bytes) → bytes 32..63
        var middle = BlockTransfer.getBlockPayload(full, new BlockOption(1, true, 1));
        assertThat(middle).hasSize(32);
        assertThat(middle[0]).isEqualTo(full[32]);
        // last (short) block → bytes 96..99
        var last = BlockTransfer.getBlockPayload(full, new BlockOption(3, false, 1));
        assertThat(last).hasSize(4);
        assertThat(last[0]).isEqualTo(full[96]);
        // out-of-range block → empty
        assertThat(BlockTransfer.getBlockPayload(full, new BlockOption(9, false, 1))).isEmpty();
    }

    @Test
    void testAssembleBlocksBlock2() {
        byte[] full = payloadOf(100, 'A');
        var blocks = BlockTransfer.splitPayload(full, 32);
        // feed the blocks out of order with Block2 options
        var messages = new java.util.ArrayList<CoapMessage>();
        for (var block : blocks) {
            messages.add(CoapMessage.builder()
                    .type(CoapType.NON_CONFIRMABLE)
                    .code(CoapCode.CONTENT)
                    .messageId(block.num())
                    .token(new byte[]{1})
                    .option(new CoapOption(CoapOption.BLOCK2, block.encode()))
                    .payload(BlockTransfer.getBlockPayload(full, block))
                    .build());
        }
        java.util.Collections.reverse(messages);
        assertThat(BlockTransfer.assembleBlocks(messages)).isEqualTo(full);
    }

    @Test
    void testAssembleBlocksBlock1() {
        byte[] full = payloadOf(50, 'B');
        var blocks = BlockTransfer.splitPayload(full, 32);
        var messages = new java.util.ArrayList<CoapMessage>();
        for (var block : blocks) {
            messages.add(CoapMessage.builder()
                    .type(CoapType.CONFIRMABLE)
                    .code(CoapCode.CHANGED)
                    .messageId(block.num())
                    .token(new byte[]{2})
                    .option(new CoapOption(CoapOption.BLOCK1, block.encode()))
                    .payload(BlockTransfer.getBlockPayload(full, block))
                    .build());
        }
        java.util.Collections.reverse(messages);
        assertThat(BlockTransfer.assembleBlocks(messages)).isEqualTo(full);
    }

    @Test
    void testAssembleBlocksEmptyThrows() {
        assertThatThrownBy(() -> BlockTransfer.assembleBlocks(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testBlockPredicatesAndAccessors() {
        var withBlock2 = CoapMessage.builder()
                .type(CoapType.NON_CONFIRMABLE)
                .code(CoapCode.CONTENT)
                .messageId(1)
                .token(new byte[]{1})
                .option(new CoapOption(CoapOption.BLOCK2, new BlockOption(2, true, 1).encode()))
                .build();
        assertThat(BlockTransfer.hasBlock2(withBlock2)).isTrue();
        assertThat(BlockTransfer.hasBlock1(withBlock2)).isFalse();
        assertThat(BlockTransfer.getBlock2(withBlock2).num()).isEqualTo(2);
        assertThat(BlockTransfer.getBlock1(withBlock2)).isNull();

        var withBlock1 = CoapMessage.builder()
                .type(CoapType.CONFIRMABLE)
                .code(CoapCode.POST)
                .messageId(2)
                .token(new byte[]{2})
                .option(new CoapOption(CoapOption.BLOCK1, new BlockOption(0, false, 1).encode()))
                .build();
        assertThat(BlockTransfer.hasBlock1(withBlock1)).isTrue();
        assertThat(BlockTransfer.hasBlock2(withBlock1)).isFalse();
        assertThat(BlockTransfer.getBlock1(withBlock1).num()).isZero();
        assertThat(BlockTransfer.getBlock2(withBlock1)).isNull();
    }
}
