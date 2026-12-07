package ssg.legoflow.database.redis.client;

import ssg.legoflow.database.redis.protocol.RespCodec;
import ssg.legoflow.database.redis.protocol.RespParser;
import ssg.legoflow.database.redis.protocol.RespType;
import ssg.legoflow.database.redis.transport.RedisTransport;
import ssg.legoflow.database.redis.transport.RedisTransportStreamAdapter;
import ssg.legoflow.database.redis.transport.SocketRedisTransport;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
/**
 * Redis client for connecting to a Redis server.
 *
 * <p>Supports command execution, pipelining, and pub/sub subscriptions.
 * Uses the RESP protocol for wire-format encoding/decoding.
 *
 * <p>The shared core of both transport branches (enforce_dpdf Phase 11):
 * all I/O goes through a {@link RedisTransport} via the bounded stream view
 * ({@link RedisTransportStreamAdapter}). The direct-socket branch connects
 * a {@link SocketRedisTransport} (bounded read: 60 s SO_TIMEOUT — before
 * Phase 11 the read was UNBOUNDED, pinning the calling thread on a silent
 * peer); the DP/DF/service branch passes a {@code PipelineRedisTransport}
 * driven by the service manager.
 *
 * @since 0.1.0
 */
public final class RedisClient implements AutoCloseable {

    private final String host;
    private final int port;
    private RedisTransport transport;
    private OutputStream output;
    private RespParser parser;

    /**
     * Creates a client targeting the given host and port (direct-socket
     * branch — {@link #connect()} opens a {@link SocketRedisTransport}).
     *
     * @param host the server host
     * @param port the server port
     */
    public RedisClient(String host, int port) {
        this.host = Objects.requireNonNull(host);
        this.port = port;
    }

    /**
     * Creates a client over an already-connected transport (shared core —
     * the DP/DF/service branch passes its {@code PipelineRedisTransport}).
     *
     * @param transport the open transport to use
     * @throws IllegalStateException if the transport is not open
     */
    public RedisClient(RedisTransport transport) {
        this(transport, RedisTransportStreamAdapter.DEFAULT_MAX_READ_WAIT_MS);
    }

    /**
     * Creates a client over an already-connected transport with a custom
     * stream-view read-wait cap (the service branch's configurable
     * per-read budget — defaults to 60 s, matching the socket branch's
     * SO_TIMEOUT/adapter parity).
     *
     * @param transport      the open transport to use
     * @param maxReadWaitMs  cap on a single read's wait for the next byte
     * @throws IllegalStateException if the transport is not open
     */
    public RedisClient(RedisTransport transport, long maxReadWaitMs) {
        this.host = null;
        this.port = -1;
        Objects.requireNonNull(transport);
        if (!transport.isOpen()) {
            throw new IllegalStateException("Redis transport is not open");
        }
        attach(transport, maxReadWaitMs);
    }

    /**
     * Connects to the Redis server (direct-socket branch).
     *
     * <p>The read is bounded: 60 s SO_TIMEOUT (a silent peer surfaces as a
     * timeout the stream adapter retries up to its own cap, then as a
     * {@code SocketTimeoutException} — never as a silent EOF, and never
     * pinning the caller forever).
     *
     * @throws IOException if connection fails
     */
    public void connect() throws IOException {
        attach(new SocketRedisTransport(host, port, SocketRedisTransport.CLIENT_SO_TIMEOUT_MS));
    }

    private void attach(RedisTransport transport) {
        attach(transport, RedisTransportStreamAdapter.DEFAULT_MAX_READ_WAIT_MS);
    }

    private void attach(RedisTransport transport, long maxReadWaitMs) {
        this.transport = transport;
        var adapter = new RedisTransportStreamAdapter(transport, maxReadWaitMs);
        this.output = adapter.getOutputStream();
        this.parser = new RespParser(adapter.getInputStream());
    }

    /**
     * Sends a command and returns the response.
     *
     * @param args command name followed by arguments
     * @return the response
     * @throws IOException if I/O fails
     */
    public RespType execute(String... args) throws IOException {
        byte[] data = RespCodec.encodeCommand(args);
        synchronized (output) {
            output.write(data);
            output.flush();
        }
        return parser.parse();
    }

    /**
     * Sends a command without waiting for a response.
     *
     * @param args command name followed by arguments
     * @throws IOException if I/O fails
     */
    public void send(String... args) throws IOException {
        byte[] data = RespCodec.encodeCommand(args);
        synchronized (output) {
            output.write(data);
            output.flush();
        }
    }

    /**
     * Reads the next response from the server.
     *
     * @return the response
     * @throws IOException if I/O fails
     */
    public RespType receive() throws IOException {
        return parser.parse();
    }

    // ---- Convenience methods ----

    /**
     * SET key value.
     *
     * @param key   the key
     * @param value the value
     * @return "OK" response
     * @throws IOException if I/O fails
     */
    public String set(String key, String value) throws IOException {
        RespType response = execute("SET", key, value);
        return extractString(response);
    }

    /**
     * GET key.
     *
     * @param key the key
     * @return the value, or null
     * @throws IOException if I/O fails
     */
    public String get(String key) throws IOException {
        RespType response = execute("GET", key);
        return extractString(response);
    }

    /**
     * DEL key(s).
     *
     * @param keys the keys to delete
     * @return number of keys deleted
     * @throws IOException if I/O fails
     */
    public long del(String... keys) throws IOException {
        String[] args = new String[keys.length + 1];
        args[0] = "DEL";
        System.arraycopy(keys, 0, args, 1, keys.length);
        RespType response = execute(args);
        return extractLong(response);
    }

    /**
     * PING.
     *
     * @return "PONG"
     * @throws IOException if I/O fails
     */
    public String ping() throws IOException {
        return extractString(execute("PING"));
    }

    /**
     * Creates a pipeline for batching commands.
     *
     * @return a new pipeline
     */
    public RedisPipeline pipeline() {
        return new RedisPipeline(this);
    }

    /**
     * Creates a subscriber for pub/sub.
     *
     * @return a new subscriber
     */
    public RedisSubscriber subscriber() {
        return new RedisSubscriber(this);
    }

    /**
     * Sends raw bytes to the server.
     *
     * @param data the bytes
     * @throws IOException if I/O fails
     */
    public void sendRaw(byte[] data) throws IOException {
        synchronized (output) {
            output.write(data);
            output.flush();
        }
    }

    /**
     * Returns the underlying parser.
     *
     * @return the parser
     */
    RespParser parser() {
        return parser;
    }

    /**
     * Returns whether the client is connected.
     *
     * @return true if connected
     */
    public boolean isConnected() {
        return transport != null && transport.isOpen();
    }

    /**
     * Returns the transport this client is attached to (null before
     * {@link #connect()} on the socket branch).
     */
    public RedisTransport transport() {
        return transport;
    }

    @Override
    public void close() {
        if (transport != null) {
            transport.close(); // idempotent per the ByteTransport contract
        }
    }

    // ---- Extraction helpers ----

    /**
     * Extracts a string from a RESP response.
     *
     * @param response the RESP type
     * @return string value, or null
     */
    public static String extractString(RespType response) {
        return switch (response) {
            case RespType.SimpleString ss -> ss.value();
            case RespType.BulkString bs -> bs.asString();
            case RespType.Integer i -> String.valueOf(i.value());
            case RespType.Error err -> throw new RuntimeException("Redis error: " + err.fullMessage());
            case null -> null;
            default -> response.toString();
        };
    }

    /**
     * Extracts a long from a RESP response.
     *
     * @param response the RESP type
     * @return long value
     */
    public static long extractLong(RespType response) {
        return switch (response) {
            case RespType.Integer i -> i.value();
            case RespType.BulkString bs -> Long.parseLong(bs.asString());
            case RespType.Error err -> throw new RuntimeException("Redis error: " + err.fullMessage());
            default -> throw new IllegalArgumentException("Expected integer, got: " + response);
        };
    }

    /**
     * Extracts a list of strings from a RESP array response.
     *
     * @param response the RESP array
     * @return list of strings
     */
    public static List<String> extractStringList(RespType response) {
        if (response instanceof RespType.Array arr && arr.elements() != null) {
            List<String> result = new ArrayList<>();
            for (RespType element : arr.elements()) {
                result.add(extractString(element));
            }
            return result;
        }
        return List.of();
    }
}
