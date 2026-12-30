package ssg.legoflow.messaging.amqp.transport;

import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import java.nio.ByteBuffer;

/**
 * Stateful codec that accumulates raw bytes and emits complete AMQP frames.
 *
 * <p>Introduced as a Phase 1 context-wiring seam; the full
 * ChannelHandler accumulation logic lives in
 * {@link AmqpFrameCodecImpl} (FrameExtractor + FrameAccumulator).
 */
public interface AmqpFrameCodec extends ChannelHandler {

    /** Encode a frame to a ByteBuffer for outbound write. */
    ByteBuffer encode(Object frame);
}
