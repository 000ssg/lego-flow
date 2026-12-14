package ssg.legoflow.database.redis.client;

import org.junit.jupiter.api.*;
import ssg.legoflow.database.redis.RedisCommand;
import ssg.legoflow.database.redis.codec.RedisCodec;
import ssg.legoflow.database.redis.channel.RedisChannelHandler;
import ssg.legoflow.database.redis.protocol.RespType;
import ssg.legoflow.database.redis.server.RedisServer;
import ssg.legoflow.service.channel.DataChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

/**
 * Client-side surface: {@link RedisPipeline} batch execution, the
 * {@link RedisCodec} RESP array encoding + buffer pool, and
 * {@link RedisChannelHandler} forwarding.
 */
class ClientPipelinesTest {

    private static RedisServer server;
    private RedisClient client;

    @BeforeAll
    static void startServer() throws IOException {
        server = new RedisServer();
        server.start(0);
    }

    @AfterAll
    static void stopServer() { server.close(); }

    @BeforeEach
    void connect() throws IOException {
        client = new RedisClient("127.0.0.1", server.port());
        client.connect();
        client.execute("FLUSHALL");
    }

    @AfterEach
    void disconnect() { client.close(); }

    // ---- pipeline ----

    @Test
    void pipelineExecutesQueuedCommandsInOrder() throws IOException {
        var pipeline = client.pipeline();
        pipeline.add("SET", "k", "v").add("GET", "k").add("PING");
        assertThat(pipeline.size()).isEqualTo(3);

        var responses = pipeline.execute();
        assertThat(responses).hasSize(3);
        assertThat(responses.get(0)).isEqualTo(new RespType.SimpleString("OK"));
        assertThat(RedisClient.extractString(responses.get(1))).isEqualTo("v");
        assertThat(RedisClient.extractString(responses.get(2))).isEqualTo("PONG");

        // the pipeline is reusable
        assertThat(pipeline.size()).isEqualTo(0);
    }

    @Test
    void pipelineEmptyExecuteAndDiscard() throws IOException {
        var pipeline = client.pipeline();
        assertThat(pipeline.execute()).isEmpty();
        pipeline.add("SET", "k", "v");
        pipeline.discard();
        assertThat(pipeline.size()).isEqualTo(0);
        assertThat(pipeline.execute()).isEmpty();
        // discarded commands never ran
        assertThat(RedisClient.extractString(client.execute("GET", "k"))).isNull();
    }

    // ---- codec ----

    @Test
    void codecEncodesExactRespArrayBytes() {
        var bytes = RedisCodec.encode(new RedisCommand("SET", List.of("k", "v")));
        assertThat(new String(bytes, StandardCharsets.US_ASCII))
                .isEqualTo("*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$1\r\nv\r\n");
    }

    @Test
    void codecEncodeUppercasesCommandAndHandlesNoArgs() {
        var bytes = RedisCodec.encode(new RedisCommand("get", List.of()));
        assertThat(new String(bytes, StandardCharsets.US_ASCII)).isEqualTo("*1\r\n$3\r\nGET\r\n");
    }

    @Test
    void codecDecodeIsSimplifiedStub() {
        var decoded = RedisCodec.decode(
                RedisCodec.encode(new RedisCommand("GET", List.of("k"))));
        assertThat(decoded.getCommand()).isEqualTo("UNKNOWN");
        assertThat(decoded.getArguments()).isEmpty();
    }

    // ---- channel handler ----

    /** Minimal recording DataChannel (same shape as the service-module fake). */
    static final class FakeChannel implements DataChannel {
        final BlockingQueue<byte[]> written = new LinkedBlockingQueue<>();
        final AtomicBoolean open = new AtomicBoolean(true);
        volatile IOException writeError;

        @Override
        public int read(ByteBuffer buffer) { return 0; }

        @Override
        public int write(ByteBuffer buffer) throws IOException {
            if (writeError != null) throw writeError;
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            written.add(data);
            return data.length;
        }

        @Override
        public boolean isOpen() { return open.get(); }

        @Override
        public SelectionKey getSelectionKey() { return null; }

        @Override
        public void close() { open.set(false); }
    }

    @Test
    void channelHandlerForwardsReads() throws IOException {
        var handler = new RedisChannelHandler();
        var channel = new FakeChannel();
        handler.onRead(channel, ByteBuffer.wrap("ping".getBytes(StandardCharsets.US_ASCII)));
        var forwarded = channel.written.poll();
        assertThat(new String(forwarded, StandardCharsets.US_ASCII)).isEqualTo("ping");
    }

    @Test
    void channelHandlerIgnoresNullAndEmptyBuffers() throws IOException {
        var handler = new RedisChannelHandler();
        var channel = new FakeChannel();
        handler.onRead(channel, null);
        handler.onRead(channel, ByteBuffer.wrap(new byte[0]));
        assertThat(channel.written).isEmpty();
    }

    @Test
    void channelHandlerWriteFailureRoutesToOnError() throws IOException {
        var handler = new RedisChannelHandler();
        var channel = new FakeChannel();
        channel.writeError = new IOException("boom");
        // must not throw
        assertThatCode(() -> handler.onRead(channel, ByteBuffer.wrap("x".getBytes(StandardCharsets.US_ASCII))))
                .doesNotThrowAnyException();
        // lifecycle no-ops
        assertThatCode(() -> {
            handler.onWrite(channel);
            handler.onConnect(channel);
            handler.onDisconnect(channel);
        }).doesNotThrowAnyException();
    }
}
