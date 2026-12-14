package ssg.legoflow.coap.demo;

import ssg.legoflow.coap.client.CoapClient;
import ssg.legoflow.coap.client.CoapClientConfig;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.protocol.ContentFormat;
import ssg.legoflow.coap.resource.CoapExchange;
import ssg.legoflow.coap.resource.CoapResource;
import ssg.legoflow.coap.server.CoapServer;
import ssg.legoflow.coap.server.CoapServerConfig;
import ssg.legoflow.coap.transport.CoapDatagramSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.DatagramChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Demonstrates CoAP reliable delivery (RFC 7252 §4.2): CON messages,
 * ACK correlation, and client-side retransmission with exponential
 * backoff under injected loss.
 *
 * <p>Both scenarios run the service-branch client shape
 * ({@code CoapClient(config, sink)} + {@code onDatagram(ByteBuffer)} fed
 * from a receive vthread) so the demo's loss injection wraps the
 * {@link CoapDatagramSink} seam — the same seam the DP/DF branch passes a
 * manager-driven channel into.
 *
 * <p><b>Scenario 1 — recovery.</b> The sink drops the first two datagrams
 * of a GET. The client's retransmit loop (initial send + one retransmit
 * after each ACK timeout, the timeout doubling per attempt) recovers: the
 * third datagram is delivered, the server's piggybacked ACK completes the
 * request, and the payload arrives. Three datagrams sent, two dropped.
 *
 * <p><b>Scenario 2 — bounded failure.</b> The sink drops every datagram.
 * The request must fail after the retransmit budget with an
 * {@code IOException} carrying the "timed out after N retransmissions"
 * message — a silent server never hangs the client (the bounded-failure
 * contract the module's E2E pins at the RFC budgets; here at demo speeds).
 *
 * @since 0.2.0
 */
public final class CoapReliabilityDemo {

    private static final Logger LOG = LoggerFactory.getLogger(CoapReliabilityDemo.class);

    /** Demo-scale ACK timeout (RFC 7252 public-network default is 2000 ms). */
    static final long ACK_TIMEOUT_MS = 200;
    /** Demo-scale retransmit budget (RFC 7252 default is 4). */
    static final int MAX_RETRANSMIT = 2;

    /**
     * Results from running the full demo.
     *
     * @param recoveredPayloadReceived true if the loss-recovered GET returned the served payload
     * @param recoveredDatagramsSent   total CON datagrams handed to the sink for the recovered request
     * @param recoveredDatagramsDropped total CON datagrams the sink dropped for the recovered request
     * @param totalLossTimedOut        true if the all-loss GET failed with the retransmit-budget timeout
     * @param totalLossRetransmits     the retransmit budget the failure message reports
     * @param totalLossElapsedMs       wall time from request start to the bounded failure
     */
    public record Results(
            boolean recoveredPayloadReceived,
            int recoveredDatagramsSent,
            int recoveredDatagramsDropped,
            boolean totalLossTimedOut,
            int totalLossRetransmits,
            long totalLossElapsedMs
    ) {}

    /**
     * Runs both reliability scenarios against an in-house {@link CoapServer}
     * on an ephemeral loopback UDP port.
     *
     * @return the results
     * @throws Exception if the server cannot start
     */
    public static Results runAll() throws Exception {
        var server = new CoapServer(CoapServerConfig.withPort(0));
        server.add(new PayloadResource());
        server.start();

        try {
            int port = server.getPort();
            LOG.info("Reliability demo server on port {}", port);
            var config = new CoapClientConfig("127.0.0.1", port, ACK_TIMEOUT_MS, MAX_RETRANSMIT, 512);

            // Scenario 1: drop the first two datagrams, deliver the rest
            boolean recoveredPayloadReceived;
            int recoveredSends;
            int recoveredDrops;
            try (var wired = new WiredClient(config, 2)) {
                var response = wired.client().get("/payload");
                // CoapCode is a value class, not an enum — compare with equals
                recoveredPayloadReceived = CoapCode.CONTENT.equals(response.code())
                        && "reliability-payload".equals(response.getPayloadString());
                recoveredSends = wired.sends();
                recoveredDrops = wired.dropped();
                LOG.info("Recovery: code={} payload={} sends={} dropped={}",
                        response.code(), response.getPayloadString(), recoveredSends, recoveredDrops);
            }

            // Scenario 2: drop every datagram — the request must fail, not hang
            long started = System.nanoTime();
            String errorMessage = null;
            try (var wired = new WiredClient(config, Integer.MAX_VALUE)) {
                wired.client().get("/payload");
            } catch (IOException e) {
                errorMessage = e.getMessage();
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            boolean totalLossTimedOut = errorMessage != null
                    && errorMessage.contains("timed out after " + MAX_RETRANSMIT + " retransmissions");
            LOG.info("Total loss: error={} elapsed={}ms", errorMessage, elapsedMs);

            return new Results(
                    recoveredPayloadReceived,
                    recoveredSends,
                    recoveredDrops,
                    totalLossTimedOut,
                    MAX_RETRANSMIT,
                    elapsedMs);
        } finally {
            server.stop();
        }
    }

    /**
     * The service-branch client shape for the demo: a channel-less
     * {@link CoapClient} whose datagrams go out through a {@link LossySink}
     * over an owned {@link DatagramChannel} and whose replies are fed in
     * through {@code onDatagram} by a receive vthread. The sink drops the
     * first {@code dropFirst} datagrams it is handed (loss injection at the
     * seam) and forwards the rest.
     */
    private static final class WiredClient implements AutoCloseable {

        private final CoapClient client;
        private final DatagramChannel channel;
        private final LossySink sink;
        private final Thread receiveThread;
        private final AtomicBoolean open = new AtomicBoolean(true);

        WiredClient(CoapClientConfig config, int dropFirst) throws IOException {
            this.channel = DatagramChannel.open();
            channel.configureBlocking(true);
            this.sink = new LossySink(channel, dropFirst);
            this.client = new CoapClient(config, sink);
            this.receiveThread = Thread.ofVirtual().name("coap-reliability-demo-recv").start(() -> {
                var buffer = ByteBuffer.allocate(1500);
                while (open.get()) {
                    try {
                        buffer.clear();
                        var source = channel.receive(buffer);
                        if (source == null) continue;
                        buffer.flip();
                        client.onDatagram(buffer);
                    } catch (IOException e) {
                        break; // channel closed
                    }
                }
            });
        }

        CoapClient client() {
            return client;
        }

        int sends() {
            return sink.sends();
        }

        int dropped() {
            return sink.dropped();
        }

        @Override
        public void close() {
            open.set(false);
            try {
                channel.close();
            } catch (IOException e) {
                // already closed
            }
            try {
                receiveThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            client.close();
        }
    }

    /**
     * A send-side loss injector around the real channel: drops the first
     * {@code dropFirst} datagrams it is handed, forwards the rest.
     */
    private static final class LossySink implements CoapDatagramSink {

        private final DatagramChannel channel;
        private final int dropFirst;
        private final AtomicInteger sends = new AtomicInteger();
        private final AtomicInteger dropped = new AtomicInteger();

        LossySink(DatagramChannel channel, int dropFirst) {
            this.channel = channel;
            this.dropFirst = dropFirst;
        }

        @Override
        public void send(ByteBuffer data, SocketAddress to) throws IOException {
            if (sends.incrementAndGet() <= dropFirst) {
                dropped.incrementAndGet();
                return;
            }
            channel.send(data, to);
        }

        int sends() {
            return sends.get();
        }

        int dropped() {
            return dropped.get();
        }
    }

    /** Serves the fixed reliability payload on GET /payload. */
    private static final class PayloadResource extends CoapResource {

        PayloadResource() {
            super("payload", "/payload", false);
            getAttributes().contentFormat(ContentFormat.TEXT_PLAIN.value()).title("Reliability Payload");
        }

        @Override
        public void handleGet(CoapExchange exchange) {
            exchange.respond(CoapCode.CONTENT,
                    "reliability-payload".getBytes(StandardCharsets.UTF_8),
                    ContentFormat.TEXT_PLAIN.value());
        }
    }

    /**
     * Runs the demo and prints the results.
     *
     * @param args unused
     * @throws Exception if the demo fails
     */
    public static void main(String[] args) throws Exception {
        var results = runAll();
        System.out.println("CoAP Reliability Demo Results");
        System.out.println("  recovered payload received : " + results.recoveredPayloadReceived());
        System.out.println("  recovered datagrams sent   : " + results.recoveredDatagramsSent());
        System.out.println("  recovered datagrams dropped: " + results.recoveredDatagramsDropped());
        System.out.println("  total loss timed out       : " + results.totalLossTimedOut());
        System.out.println("  total loss elapsed         : " + results.totalLossElapsedMs() + " ms");
    }
}
