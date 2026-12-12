package ssg.legoflow.network.telnet.gateway;

import ssg.legoflow.network.telnet.base.TelnetCommand;
import ssg.legoflow.network.telnet.base.TelnetConnection;
import ssg.legoflow.network.telnet.base.TelnetOption;
import ssg.legoflow.service.channel.InMemoryByteTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * L2 tests for the shared telnet protocol core (enforce_dpdf Phase 8):
 * two {@code TelnetConnection} instances over the service module's
 * in-memory transport pair — the same core both transport branches
 * attach, verified at the byte level (IAC escaping, negotiation,
 * subnegotiation) without any socket.
 */
@Timeout(30)
class TelnetConnectionPairTest {

    /**
     * One side of the pair: a connection over one half of the in-memory
     * pair (each half carries both directions of the link), plus a
     * virtual-thread reader pump feeding the connection.
     */
    private static final class Side {
        final TelnetConnection connection;
        final InMemoryByteTransport transport;
        final Thread pump;

        Side(InMemoryByteTransport transport, Consumer<TelnetConnection.Builder> configure) {
            this.transport = transport;
            var builder = TelnetConnection.builder()
                    .writer(bytes -> transport.send(ByteBuffer.wrap(bytes)));
            configure.accept(builder);
            this.connection = builder.build();
            this.pump = Thread.ofVirtual().name("telnet-l2-pump").start(this::pumpLoop);
        }

        private void pumpLoop() {
            while (transport.isOpen()) {
                var buf = ByteBuffer.allocate(65536);
                int n;
                try {
                    n = transport.receive(buf);
                } catch (Exception e) {
                    return;
                }
                if (n < 0) break;
                var arr = new byte[n];
                buf.position(0);
                buf.limit(n);
                buf.get(arr);
                // feed + flush: the parser delivers accumulated data only
                // on flush() or an IAC byte.
                connection.feed(arr);
                connection.flush();
            }
        }
    }

    /** Collects byte[] callbacks into one buffer until the total is reached. */
    private static final class Collector {
        private final byte[] sink;
        final CountDownLatch full;
        private int filled;

        Collector(int expectedTotal) {
            this.sink = new byte[expectedTotal];
            this.full = new CountDownLatch(1);
        }

        void accept(byte[] data) {
            synchronized (this) {
                System.arraycopy(data, 0, sink, filled, data.length);
                filled += data.length;
                if (filled >= sink.length) full.countDown();
            }
        }

        byte[] value() { return sink; }
    }

    @Test
    void testDataRoundTripUnescapesIac() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        var client = new Side(pair[0], b -> {});
        var collected = new Collector(3);
        var server = new Side(pair[1], b -> b.onData(collected::accept));
        try {
            // A raw 0xFF in application data must be doubled on the wire
            // and restored on the peer side — the byte the peer sees is
            // the byte the sender sent.
            client.connection.send(new byte[]{0, (byte) 0xFF, 1});
            assertThat(collected.full.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(collected.value()).containsExactly(0, (byte) 0xFF, 1);
        } finally {
            pair[0].close();
            pair[1].close();
            client.pump.join(2000);
            server.pump.join(2000);
        }
    }

    @Test
    void testNegotiationExchange() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        var client = new Side(pair[0], b -> {});
        var cmdRef = new AtomicReference<TelnetCommand>();
        var optRef = new AtomicReference<Integer>();
        var latch = new CountDownLatch(1);
        var server = new Side(pair[1], b -> b.onNegotiate((cmd, opt) -> {
            cmdRef.set(cmd);
            optRef.set(opt);
            latch.countDown();
        }));
        try {
            client.connection.sendNegotiate(TelnetCommand.DO, TelnetOption.ECHO.code());
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cmdRef.get()).isEqualTo(TelnetCommand.DO);
            assertThat(optRef.get()).isEqualTo(TelnetOption.ECHO.code());
        } finally {
            pair[0].close();
            pair[1].close();
            client.pump.join(2000);
            server.pump.join(2000);
        }
    }

    @Test
    void testSubnegotiationRoundTrip() throws Exception {
        var pair = InMemoryByteTransport.createPair();
        var client = new Side(pair[0], b -> {});
        var optionRef = new AtomicReference<Integer>();
        var dataRef = new AtomicReference<List<Integer>>();
        var latch = new CountDownLatch(1);
        var server = new Side(pair[1], b -> b.onSubnegotiation(evt -> {
            optionRef.set(evt.option());
            dataRef.set(evt.data());
            latch.countDown();
        }));
        try {
            // TTYPE IS request: SB TTYPE 0x01 <space> SE
            client.connection.sendSubnegotiation(
                    TelnetOption.TTYPE.code(), new byte[]{0x01, 0x20});
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(optionRef.get()).isEqualTo(TelnetOption.TTYPE.code());
            // SB...SE must carry the request bytes unmodified.
            assertThat(dataRef.get()).contains(0x01, 0x20);
        } finally {
            pair[0].close();
            pair[1].close();
            client.pump.join(2000);
            server.pump.join(2000);
        }
    }
}
