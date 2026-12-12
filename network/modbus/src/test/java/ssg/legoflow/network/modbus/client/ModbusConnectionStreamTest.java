package ssg.legoflow.network.modbus.client;

import org.junit.jupiter.api.Test;
import ssg.legoflow.network.modbus.protocol.MbapHeader;
import ssg.legoflow.network.modbus.protocol.ModbusCodec;
import ssg.legoflow.network.modbus.protocol.ModbusFrame;
import ssg.legoflow.network.modbus.server.DeviceMemory;
import ssg.legoflow.network.modbus.server.RequestHandler;
import ssg.legoflow.service.channel.ByteTransportStreamAdapter;
import ssg.legoflow.service.channel.InMemoryByteTransport;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
/**
 * L2 tests for the stream seam the extraction creates (enforce_dpdf
 * Phase 7): the shared {@code ModbusConnection} core over the service
 * module's in-memory transport pair — the same streams the DP/DF/service
 * branch attaches, minus the socket.
 */
class ModbusConnectionStreamTest {

    @Test
    void testStreamConnectionRoundTripThroughRequestHandler() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        var clientStreams = new ByteTransportStreamAdapter(pair[0], 2000);
        var serverStreams = new ByteTransportStreamAdapter(pair[1], 2000);

        var client = new ModbusClient(
                new ModbusConnection(clientStreams.getInputStream(), clientStreams.getOutputStream(), clientStreams),
                1);

        var memory = new DeviceMemory();
        memory.writeHoldingRegisters(0, new int[]{11, 22, 33});
        var handler = new RequestHandler(memory);

        var server = Thread.ofVirtual().name("modbus-l2-server").start(() -> {
            try {
                var in = serverStreams.getInputStream();
                var out = serverStreams.getOutputStream();
                while (true) {
                    ModbusFrame request = ModbusCodec.read(in);
                    byte[] responsePdu = handler.handle(request.pdu());
                    var header = MbapHeader.request(
                            request.header().transactionId(),
                            request.header().unitId(),
                            responsePdu.length);
                    ModbusCodec.write(new ModbusFrame(header, responsePdu), out);
                }
            } catch (Exception expected) {
                // Client closed the stream view — the serve loop ends.
            }
        });

        try {
            int[] values = client.readHoldingRegisters(0, 3);
            assertThat(values).containsExactly(11, 22, 33);

            client.writeSingleRegister(0, 42);
            values = client.readHoldingRegisters(0, 1);
            assertThat(values).containsExactly(42);
        } finally {
            client.close();
            server.join(2000);
        }
        assertThat(server.isAlive()).isFalse();
    }

    @Test
    void testIsConnectedTracksClose() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        var streams = new ByteTransportStreamAdapter(pair[0], 2000);
        var connection = new ModbusConnection(
                streams.getInputStream(), streams.getOutputStream(), streams);
        assertThat(connection.isConnected()).isTrue();
        connection.close();
        assertThat(connection.isConnected()).isFalse();
    }
}
