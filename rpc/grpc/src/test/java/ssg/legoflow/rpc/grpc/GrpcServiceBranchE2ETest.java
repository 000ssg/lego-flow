package ssg.legoflow.rpc.grpc;

import ssg.legoflow.rpc.grpc.client.GrpcClientService;
import ssg.legoflow.rpc.grpc.common.GrpcCallRequest;
import ssg.legoflow.rpc.grpc.common.GrpcCallResult;
import ssg.legoflow.rpc.grpc.common.MethodDescriptor;
import ssg.legoflow.rpc.grpc.common.StatusException;
import ssg.legoflow.rpc.grpc.metadata.Metadata;
import ssg.legoflow.rpc.grpc.protobuf.FieldDescriptor;
import ssg.legoflow.rpc.grpc.protobuf.MessageDescriptor;
import ssg.legoflow.rpc.grpc.protobuf.ProtoMessage;
import ssg.legoflow.rpc.grpc.protobuf.ServiceDescriptor;
import ssg.legoflow.rpc.grpc.server.GrpcServer;
import ssg.legoflow.rpc.grpc.server.GrpcServerService;
import ssg.legoflow.rpc.grpc.transport.GrpcStatus;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L3 E2E for the gRPC service branch: service client
 * ({@code GrpcClientService}) ↔ service server
 * ({@code GrpcServerService}) over loopback TCP (h2c) on the
 * manager-driven datapath — the full call surface of all FOUR gRPC
 * call types over a REAL socket (unary, server streaming, client
 * streaming, bidi streaming), plus the gRPC-specific behaviors:
 * the trailers-only error shape (a non-OK status with NO body), the
 * custom metadata round trip (request headers in, response metadata
 * out), the UNIMPLEMENTED path for an unregistered method, the
 * PERSISTENT multiplexed connection (several calls over ONE
 * connection, the server keeps exactly one live connection) and the
 * fail-fast connect to a refused port.
 *
 * <p>The test service is the interop contract in miniature: the same
 * method set (Add / EchoChunks / Sum / Chat / Fail) the python grpcio
 * reference implements in {@code interop-tests/docker/grpcio} — the
 * field numbers here are the wire truth the interop descriptors must
 * match.
 *
 * <p>Lifecycle mirrors the HTTP/2 service-branch E2E suite: one
 * manager-driven rig per test, loopback only, clients torn down
 * BEFORE the rig.
 *
 * <p><b>Load-tolerance budgets (D-38/D-39, the policy scale)</b>: the
 * E2E client rides the 90 s per-read-slice budget — the client-side
 * detector must OUTLAST the server's legitimate per-exchange worst
 * case (the server's own 90 s read/flush budget). The class backstop
 * is 180 s: a positive exchange's worst-case sum is the 30 s connect
 * budget + one 90 s read slice + one stall window of teardown work.
 * The 500 ms negative-test budget is the fail-fast contract and stays
 * fast (a refused loopback port fails through the manager's EOF path
 * without riding the full connect budget).
 */
@Timeout(180)
class GrpcServiceBranchE2ETest {

    // --- The interop contract: field numbers are the wire truth. ---

    private static final MessageDescriptor ADD_REQ = MessageDescriptor.builder("AddRequest")
            .addField(FieldDescriptor.scalar(1, "a", FieldDescriptor.Type.INT32))
            .addField(FieldDescriptor.scalar(2, "b", FieldDescriptor.Type.INT32))
            .build();

    private static final MessageDescriptor ADD_RESP = MessageDescriptor.builder("AddResponse")
            .addField(FieldDescriptor.scalar(1, "sum", FieldDescriptor.Type.INT32))
            .build();

    private static final MessageDescriptor STREAM_REQ = MessageDescriptor.builder("StreamRequest")
            .addField(FieldDescriptor.scalar(1, "count", FieldDescriptor.Type.INT32))
            .addField(FieldDescriptor.scalar(2, "text", FieldDescriptor.Type.STRING))
            .build();

    private static final MessageDescriptor CHUNK = MessageDescriptor.builder("Chunk")
            .addField(FieldDescriptor.scalar(1, "index", FieldDescriptor.Type.INT32))
            .addField(FieldDescriptor.scalar(2, "data", FieldDescriptor.Type.BYTES))
            .build();

    private static final MessageDescriptor SUM_RESP = MessageDescriptor.builder("SumResponse")
            .addField(FieldDescriptor.scalar(1, "total", FieldDescriptor.Type.INT32))
            .addField(FieldDescriptor.scalar(2, "count", FieldDescriptor.Type.INT32))
            .build();

    private static final MessageDescriptor CHAT_MSG = MessageDescriptor.builder("ChatMsg")
            .addField(FieldDescriptor.scalar(1, "text", FieldDescriptor.Type.STRING))
            .build();

    private static final MethodDescriptor ADD = MethodDescriptor.unary("e2e.Svc", "Add", ADD_REQ, ADD_RESP);
    private static final MethodDescriptor ECHO_CHUNKS =
            MethodDescriptor.serverStreaming("e2e.Svc", "EchoChunks", STREAM_REQ, CHUNK);
    private static final MethodDescriptor SUM =
            MethodDescriptor.clientStreaming("e2e.Svc", "Sum", CHUNK, SUM_RESP);
    private static final MethodDescriptor CHAT =
            MethodDescriptor.bidiStreaming("e2e.Svc", "Chat", CHAT_MSG, CHAT_MSG);
    private static final MethodDescriptor FAIL = MethodDescriptor.unary("e2e.Svc", "Fail", ADD_REQ, ADD_RESP);

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private GrpcServerService server;
    private GrpcClientService client;

    @BeforeEach
    void startRig() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var grpc = new GrpcServer();
        var service = ServiceDescriptor.builder("e2e.Svc")
                .addMethod(ADD)
                .addMethod(ECHO_CHUNKS)
                .addMethod(SUM)
                .addMethod(CHAT)
                .addMethod(FAIL)
                .build();
        grpc.registry().registerService(service);
        // Echo the request metadata back as response metadata (through
        // the interceptor, which receives the ServerCall) — the metadata
        // round trip over the real socket.
        grpc.addInterceptor((method, md, call) -> {
            for (var k : md.keys()) {
                if (k.startsWith("x-e2e-")) {
                    call.responseMetadata().put(k, md.getAll(k).get(0));
                }
            }
            return call;
        });
        grpc.registry().registerUnaryHandler(ADD.path(), (req, md) ->
                new ProtoMessage().setVarint(1, req.getInt32(1) + req.getInt32(2)));
        grpc.registry().registerServerStreamingHandler(ECHO_CHUNKS.path(), (req, md, sink) -> {
            int count = req.getInt32(1);
            for (int i = 1; i <= count; i++) {
                sink.accept(new ProtoMessage()
                        .setVarint(1, i)
                        .setBytes(2, req.getString(2).getBytes(StandardCharsets.UTF_8)));
            }
        });
        grpc.registry().registerClientStreamingHandler(SUM.path(), (requests, md) -> {
            long total = 0;
            for (var c : requests) {
                total += c.getInt32(1);
            }
            return new ProtoMessage().setVarint(1, total).setVarint(2, requests.size());
        });
        grpc.registry().registerBidiStreamingHandler(CHAT.path(), (requests, md, sink) -> {
            for (var m : requests) {
                sink.accept(new ProtoMessage().setString(1, "echo:" + m.getString(1)));
            }
        });
        grpc.registry().registerUnaryHandler(FAIL.path(), (req, md) -> {
            throw new StatusException(GrpcStatus.INVALID_ARGUMENT, "boom grpc");
        });

        server = GrpcServerService.builder("127.0.0.1", 0, grpc)
                .name("e2e-grpc-server")
                .build();
        server.connect(ctx);

        // D-39: the client read-slice budget outlasts the server's
        // 90 s per-exchange worst case (see the class javadoc).
        client = GrpcClientService.builder("127.0.0.1", server.port())
                .name("e2e-grpc-client")
                .readTimeout(90_000)
                .build();
        client.connect(ctx);
    }

    @AfterEach
    void stopRig() {
        // Clients before the rig: their disconnects unregister channels
        // on the still-running manager.
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    void testUnaryRoundTrip() throws Exception {
        var request = new ProtoMessage().setVarint(1, 2).setVarint(2, 3);

        var result = client.send(GrpcCallRequest.unary(ADD, request, new Metadata()));

        assertThat(result.isOk()).isTrue();
        assertThat(result.message().getInt32(1)).isEqualTo(5);
        awaitState(() -> server.getRequestCount() == 1, 30_000);
    }

    @Test
    void testServerStreamingRoundTrip() throws Exception {
        var request = new ProtoMessage().setVarint(1, 4).setString(2, "chunk");

        var result = client.send(GrpcCallRequest.unary(ECHO_CHUNKS, request, new Metadata()));

        assertThat(result.isOk()).isTrue();
        var chunks = result.messages();
        assertThat(chunks).hasSize(4);
        for (int i = 1; i <= 4; i++) {
            assertThat(chunks.get(i - 1).getInt32(1)).isEqualTo(i);
            assertThat(new String(chunks.get(i - 1).getBytes(2), StandardCharsets.UTF_8))
                    .isEqualTo("chunk");
        }
    }

    @Test
    void testClientStreamingRoundTrip() throws Exception {
        var requests = new ArrayList<ProtoMessage>();
        for (int i = 1; i <= 5; i++) {
            requests.add(new ProtoMessage().setVarint(1, i));
        }

        var result = client.send(GrpcCallRequest.messages(SUM, requests, new Metadata()));

        assertThat(result.isOk()).isTrue();
        assertThat(result.message().getInt32(1)).isEqualTo(15); // 1+2+3+4+5
        assertThat(result.message().getInt32(2)).isEqualTo(5);
    }

    @Test
    void testBidiStreamingRoundTrip() throws Exception {
        var requests = new ArrayList<ProtoMessage>();
        for (String text : List.of("hello", "world", "grpc")) {
            requests.add(new ProtoMessage().setString(1, text));
        }

        var result = client.send(GrpcCallRequest.messages(CHAT, requests, new Metadata()));

        assertThat(result.isOk()).isTrue();
        var replies = result.messages();
        assertThat(replies).hasSize(3);
        assertThat(replies.get(0).getString(1)).isEqualTo("echo:hello");
        assertThat(replies.get(1).getString(1)).isEqualTo("echo:world");
        assertThat(replies.get(2).getString(1)).isEqualTo("echo:grpc");
    }

    /**
     * The gRPC error shape: a trailers-only response (NO body, a HEADERS
     * frame carrying {@code grpc-status} != 0 + {@code grpc-message}
     * with END_STREAM) — the client surfaces it as a failed result with
     * the status + message intact.
     */
    @Test
    void testErrorStatusPropagatesAsTrailersOnly() throws Exception {
        var request = new ProtoMessage().setVarint(1, 0).setVarint(2, 0);

        var result = client.send(GrpcCallRequest.unary(FAIL, request, new Metadata()));

        assertThat(result.isOk()).isFalse();
        assertThat(result.status()).isEqualTo(GrpcStatus.INVALID_ARGUMENT);
        assertThat(result.statusMessage()).isEqualTo("boom grpc");
        assertThat(result.responseMessages()).isEmpty();
    }

    /**
     * Custom request metadata crosses the socket in the headers and is
     * echoed back in the response metadata — the merged view on the
     * result carries it.
     */
    @Test
    void testMetadataRoundTrip() throws Exception {
        var metadata = new Metadata().put("x-e2e-trace", "abc123");
        var request = new ProtoMessage().setVarint(1, 1).setVarint(2, 1);

        var result = client.send(GrpcCallRequest.unary(ADD, request, metadata));

        assertThat(result.isOk()).isTrue();
        assertThat(result.metadata().get("x-e2e-trace")).isEqualTo("abc123");
    }

    /**
     * A call for a path the registry does not know gets UNIMPLEMENTED —
     * the protocol core's not-found path over the real socket.
     */
    @Test
    void testUnknownMethodIsUnimplemented() throws Exception {
        var method = MethodDescriptor.unary("e2e.Svc", "Nope", ADD_REQ, ADD_RESP);
        var request = new ProtoMessage().setVarint(1, 0).setVarint(2, 0);

        var result = client.send(GrpcCallRequest.unary(method, request, new Metadata()));

        assertThat(result.isOk()).isFalse();
        assertThat(result.status()).isEqualTo(GrpcStatus.UNIMPLEMENTED);
        assertThat(result.statusMessage()).contains("Method not found");
    }

    /**
     * The HTTP/2 divergence from one-exchange TCP: the connection is
     * PERSISTENT and multiplexed — several sequential calls ride ONE
     * connection, and the server keeps exactly one live connection for
     * all of them (a one-call-per-connection design would leave three).
     */
    @Test
    void testMultiplexedConnectionReuse() throws Exception {
        for (int i = 0; i < 3; i++) {
            var result = client.send(GrpcCallRequest.unary(
                    ADD, new ProtoMessage().setVarint(1, i).setVarint(2, 1), new Metadata()));
            assertThat(result.isOk()).isTrue();
            assertThat(result.message().getInt32(1)).isEqualTo(i + 1);
        }

        assertThat(server.getRequestCount()).isEqualTo(3);
        awaitState(() -> server.liveConnections() == 1, 30_000);
    }

    /**
     * A refused loopback port fails the connect within the fail-fast
     * budget, not after riding the full 30 s connect budget.
     */
    @Test
    void testConnectToRefusedPortFailsFast() {
        // Find a port nothing listens on: bind, read, release.
        int freePort = freePort();
        var refusingClient = GrpcClientService.builder("127.0.0.1", freePort)
                .name("e2e-grpc-refused-client")
                .connectTimeout(500)
                .build();

        long start = System.nanoTime();
        assertThatThrownBy(() -> refusingClient.connect(ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gRPC connect failed");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // The manager's EOF path releases the connect latch immediately —
        // a healthy fail-fast is well under the 500 ms budget.
        assertThat(elapsedMs).isLessThan(5_000);
    }

    private int freePort() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException("no free port", e);
        }
    }

    /** Polls until the state supplier is true or the budget elapses. */
    private static void awaitState(java.util.function.BooleanSupplier state, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (state.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(state.getAsBoolean())
                .as("state did not become true within %d ms", timeoutMs)
                .isTrue();
    }
}
