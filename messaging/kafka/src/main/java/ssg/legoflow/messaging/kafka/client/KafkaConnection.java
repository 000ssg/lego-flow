package ssg.legoflow.messaging.kafka.client;

import ssg.legoflow.messaging.kafka.codec.KafkaCodec;
import ssg.legoflow.messaging.kafka.common.ApiKey;
import ssg.legoflow.messaging.kafka.common.KafkaErrors;
import ssg.legoflow.messaging.kafka.protocol.ApiVersionsRequest;
import ssg.legoflow.messaging.kafka.protocol.ApiVersionsResponse;
import ssg.legoflow.messaging.kafka.protocol.RequestHeader;
import ssg.legoflow.messaging.kafka.protocol.ResponseHeader;
import ssg.legoflow.service.channel.ByteTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
/**
 * Low-level connection to a Kafka broker.
 *
 * <p>Handles frame-level send/receive with correlation IDs. All I/O flows through an
 * injected {@link ByteTransport} — this class <b>never touches a socket directly</b>
 * (the lego-flow "protocol core is headless" rule; see DECISIONS D7/D11). The transport
 * is provided by the service layer (a {@code PipelineKafkaTransport} driven by the
 * {@code SelectableChannelManager}) or, in tests, an {@code InMemoryKafkaTransport}.
 *
 * @since 0.1.0
 */
final class KafkaConnection implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaConnection.class);

    private final String clientId;
    private final AtomicInteger correlationIdCounter = new AtomicInteger(0);
    private final ByteTransport transport;
    private final Map<Short, Short> negotiatedVersions = new ConcurrentHashMap<>();

    KafkaConnection(ByteTransport transport, String clientId) {
        if (transport == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        this.transport = transport;
        this.clientId = clientId;
    }

    boolean isConnected() {
        return transport.isOpen();
    }

    /**
     * Returns the negotiated version for the given API key, capped to avoid
     * flexible-encoding versions unless the broker requires them (e.g. KRaft
     * needs OffsetFetch/OffsetCommit >= v5). Flexible encoding (KIP-482) has
     * known compatibility gaps with some reference brokers, so we stay on the
     * last non-flexible version whenever possible.
     */
    short getNegotiatedVersion(short apiKey) {
        Short stored = negotiatedVersions.get(apiKey);
        if (stored == null) {
            return (short) 0;
        }
        ApiKey key = ApiKey.forKey(apiKey);
        if (key == null) {
            return stored;
        }
        short flexibleAt = key.flexibleVersion();
        if (flexibleAt <= 0) {
            return stored;
        }
        // Allow flexible versions for APIs that KRaft requires them for.
        // OffsetFetch/OffsetCommit need >= v5 for KRaft, but flexible encoding
        // (v6+) has compatibility issues with some brokers — stay at v5.
        boolean mustBeAtLeast = (apiKey == ApiKey.OFFSET_FETCH.key() && stored >= 5)
                || (apiKey == ApiKey.OFFSET_COMMIT.key() && stored >= 5);
        if (mustBeAtLeast) {
            return (short) Math.min(stored, (short) 5);
        }
        // Cap Fetch to v5 to avoid v11+ decoder bugs with aborted transaction counts.
        if (apiKey == ApiKey.FETCH.key()) {
            return (short) Math.min(stored, (short) 5);
        }
        // Cap to the last non-flexible version.
        short capped = (short) Math.min(stored, (short) (flexibleAt - 1));
        return capped;
    }

    /**
     * Ensures API versions have been negotiated with the broker.
     * Safe to call multiple times — subsequent calls are no-ops.
     *
     * @throws IOException if the ApiVersions request fails
     */
    public void ensureNegotiated() throws IOException {
        if (!negotiatedVersions.isEmpty()) {
            return;
        }
        negotiateVersions();
    }

    /**
     * Updates the negotiated version for the given API key.
     *
     * @param apiKey the API key
     * @param version the negotiated version
     */
    void setNegotiatedVersion(short apiKey, short version) {
        negotiatedVersions.put(apiKey, version);
    }

    /**
     * Negotiates API versions with the broker by sending an ApiVersions request.
     *
     * @return the ApiVersions response
     * @throws IOException if the request fails
     */
    ApiVersionsResponse negotiateVersions() throws IOException {
        byte[] payload = KafkaCodec.encodeApiVersionsRequest((short) 0, new ApiVersionsRequest());
        ByteBuffer resp = sendAndReceive(ApiKey.API_VERSIONS.key(), (short) 0, payload);
        ApiVersionsResponse response = KafkaCodec.decodeApiVersionsResponse((short) 0, resp);

        // Store negotiated versions (error code is on the response, not per-entry)
        if (response.errorCode() == KafkaErrors.NONE.code()) {
            for (var entry : response.apiKeys()) {
                setNegotiatedVersion(entry.apiKey(), entry.maxVersion());
            }
        }

        LOG.info("Negotiated API versions: {}", negotiatedVersions);
        return response;
    }

    /**
     * Sends a request and receives the matching response body (matched by correlation ID).
     *
     * @param apiKey     the API key
     * @param apiVersion the API version
     * @param payload    the request body bytes
     * @return the response body bytes
     * @throws IOException if I/O error occurs or the transport is closed
     */
    synchronized ByteBuffer sendAndReceive(short apiKey, short apiVersion, byte[] payload) throws IOException {
        if (!transport.isOpen()) {
            throw new IOException("Connection closed");
        }
        int correlationId = correlationIdCounter.getAndIncrement();
        RequestHeader header = new RequestHeader(apiKey, apiVersion, correlationId, clientId);

        // Send request (length-prefixed frame).
        ByteBuffer request = KafkaCodec.encodeRequest(header, payload);
        transport.send(request);

        // Read response length.
        ByteBuffer lenBuf = ByteBuffer.allocate(4);
        readFully(lenBuf);
        lenBuf.flip();
        int responseLen = lenBuf.getInt();

        // Read response body.
        ByteBuffer responseBuf = ByteBuffer.allocate(responseLen);
        readFully(responseBuf);
        responseBuf.flip();

        // Verify correlation ID.
        ResponseHeader respHeader = KafkaCodec.decodeResponseHeader(responseBuf);
        if (respHeader.correlationId() != correlationId) {
            throw new IOException("Correlation ID mismatch: expected " + correlationId
                    + ", got " + respHeader.correlationId());
        }

        return responseBuf;
    }

    private void readFully(ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = transport.receiveWithTimeout(buf, 10, TimeUnit.SECONDS);
            if (n < 0) {
                if (transport.isOpen()) {
                    continue; // read timeout — keep waiting for the rest of the frame
                }
                throw new IOException("Connection closed"); // true EOF
            }
        }
    }

    @Override
    public void close() {
        transport.close();
    }
}
