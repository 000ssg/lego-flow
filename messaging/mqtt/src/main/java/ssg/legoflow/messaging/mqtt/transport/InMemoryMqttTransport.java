package ssg.legoflow.messaging.mqtt.transport;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.ByteTransport;
import ssg.legoflow.service.channel.InMemoryByteTransport;

/**
 * In-memory MQTT transport for testing without TCP sockets.
 *
 * @since 0.2.0
 */
public final class InMemoryMqttTransport extends InMemoryByteTransport implements MqttTransport {

    public InMemoryMqttTransport(java.util.concurrent.BlockingQueue<java.nio.ByteBuffer> inbound,
                                 java.util.concurrent.BlockingQueue<java.nio.ByteBuffer> outbound) {
        super(inbound, outbound);
    }

    /**
     * Creates a connected pair of in-memory transports.
     *
     * @return an array of two connected transports
     */
    public static InMemoryMqttTransport[] createPair() {
        // Four distinct queues — one per direction (WIP.md D-5): sharing the
        // outbound with the peer's inbound makes the async delivery thread
        // poll and re-offer the same queue, and the close() drain spins on
        // it (CI 131707457502). Deques: partial-read tails re-queue at head.
        var aIn = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var aOut = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var bIn = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var bOut = new java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer>();
        var a = new InMemoryMqttTransport(aIn, aOut);
        var b = new InMemoryMqttTransport(bIn, bOut);
        a.peerRef = b;
        b.peerRef = a;
        return new InMemoryMqttTransport[]{a, b};
    }

    @Override
    public DataChannel getChannel() {
        return null;
    }
}
