package ssg.legoflow.interop.grpc;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import ssg.legoflow.rpc.grpc.client.GrpcClientService;
import ssg.legoflow.rpc.grpc.common.GrpcCallRequest;
import ssg.legoflow.rpc.grpc.common.GrpcCallResult;
import ssg.legoflow.rpc.grpc.common.MethodDescriptor;
import ssg.legoflow.rpc.grpc.metadata.Metadata;
import ssg.legoflow.rpc.grpc.protobuf.FieldDescriptor;
import ssg.legoflow.rpc.grpc.protobuf.MessageDescriptor;
import ssg.legoflow.rpc.grpc.protobuf.ProtoMessage;
import ssg.legoflow.rpc.grpc.transport.GrpcStatus;
import ssg.legoflow.service.DefaultServiceContext;
import ssg.legoflow.service.manager.SelectableChannelManager;
import ssg.legoflow.service.user.ServiceUser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow gRPC <b>service branch</b>
 * ({@code GrpcClientService} — the manager-driven h2c TCP datapath,
 * the shared HTTP/2 framing/HPACK layer, and the gRPC protocol core)
 * in the CLIENT role against the reference gRPC server
 * <b>grpcio</b> (grpcio 1.62.1 — the canonical Python gRPC stack),
 * the one real reference in BOTH roles for this group.
 *
 * <p>The contract is {@code interop-tests/docker/grpcio/interop.proto}
 * — the WIRE TRUTH: the lego runtime descriptors below mirror its
 * field numbers exactly (the lego side builds no code from the proto).
 *
 * <p>Pinned behaviors (each exercised against the REAL socket):
 * <ul>
 * <li><b>Unary</b> — Add(2,3) → sum 5, protobuf wire compat
 *     (lego's runtime-encoded request DECODED by grpcio).</li>
 * <li><b>Server streaming</b> — EchoChunks(3) → three gRPC frames
 *     reassembled across the stream.</li>
 * <li><b>Client streaming</b> — five request messages in ONE h2c
 *     stream (multi-DATA + END_STREAM), Sum → 15/5.</li>
 * <li><b>Bidi streaming</b> — Chat(3) → three echoes.</li>
 * <li><b>Error status</b> — grpcio's INVALID_ARGUMENT abort arrives as
 *     the trailers-only shape (NO body, a HEADERS with
 *     {@code grpc-status} != 0 + END_STREAM); lego surfaces the status
 *     + the (percent-decoded) message.</li>
 * <li><b>Custom metadata echo</b> — the {@code x-interop-trace} request
 *     header is decoded by grpcio, echoed into the trailing metadata,
 *     and decoded by lego — the exact wire path of the HPACK
 *     new-name round trip for gRPC headers.</li>
 * <li><b>UNIMPLEMENTED</b> — a path the registry (grpcio's) does not
 *     know gets the protocol's not-found status.</li>
 * </ul>
 *
 * <p><b>Load-tolerance budgets</b>: the positive-path waits ride the
 * 30 s E2E scale (D-38) — grpcio answers in milliseconds; the lego
 * machinery + this job's load is the risk.
 *
 * @since 0.1.0
 */
@Tag("interop-grpc")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GrpcGrpcioClientInteropTest {

    private static final String GRPCIO_HOST =
            System.getProperty("interop.grpcio.host", "localhost");
    private static final int GRPCIO_PORT =
            Integer.getInteger("interop.grpcio.port", 51070);

    // --- The interop contract (interop.proto is the wire truth) ---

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

    private static final MessageDescriptor FAIL_REQ = MessageDescriptor.builder("FailRequest")
            .addField(FieldDescriptor.scalar(1, "code", FieldDescriptor.Type.INT32))
            .build();

    private static final MessageDescriptor FAIL_RESP = MessageDescriptor.builder("FailResponse")
            .addField(FieldDescriptor.scalar(1, "unused", FieldDescriptor.Type.STRING))
            .build();

    private static final MethodDescriptor ADD =
            MethodDescriptor.unary("interop.Calc", "Add", ADD_REQ, ADD_RESP);
    private static final MethodDescriptor ECHO_CHUNKS =
            MethodDescriptor.serverStreaming("interop.Calc", "EchoChunks", STREAM_REQ, CHUNK);
    private static final MethodDescriptor SUM =
            MethodDescriptor.clientStreaming("interop.Calc", "Sum", CHUNK, SUM_RESP);
    private static final MethodDescriptor CHAT =
            MethodDescriptor.bidiStreaming("interop.Calc", "Chat", CHAT_MSG, CHAT_MSG);
    private static final MethodDescriptor FAIL =
            MethodDescriptor.unary("interop.Calc", "Fail", FAIL_REQ, FAIL_RESP);

    private DefaultServiceContext ctx;
    private SelectableChannelManager manager;
    private GrpcClientService client;

    @BeforeAll
    void setUp() throws Exception {
        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        client = GrpcClientService.builder(GRPCIO_HOST, GRPCIO_PORT)
                .name("interop-grpc-client")
                .build();
        client.connect(ctx);
    }

    @AfterAll
    void tearDown() {
        if (client != null) {
            try { client.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }

    @Test
    void testUnaryAddRoundTrip() throws Exception {
        var request = new ProtoMessage().setVarint(1, 2).setVarint(2, 3);

        var result = client.send(GrpcCallRequest.unary(ADD, request, new Metadata()));

        assertThat(result.isOk()).isTrue();
        assertThat(result.message().getInt32(1)).isEqualTo(5);
    }

    @Test
    void testServerStreamingEchoChunks() throws Exception {
        var request = new ProtoMessage().setVarint(1, 3).setString(2, "chunk");

        var result = client.send(GrpcCallRequest.unary(ECHO_CHUNKS, request, new Metadata()));

        assertThat(result.isOk()).isTrue();
        var chunks = result.messages();
        assertThat(chunks).hasSize(3);
        for (int i = 1; i <= 3; i++) {
            assertThat(chunks.get(i - 1).getInt32(1)).isEqualTo(i);
            assertThat(new String(chunks.get(i - 1).getBytes(2), StandardCharsets.UTF_8))
                    .isEqualTo("chunk");
        }
    }

    @Test
    void testClientStreamingSum() throws Exception {
        var requests = new ArrayList<ProtoMessage>();
        for (int i = 1; i <= 5; i++) {
            requests.add(new ProtoMessage().setVarint(1, i));
        }

        var result = client.send(GrpcCallRequest.messages(SUM, requests, new Metadata()));

        assertThat(result.isOk()).isTrue();
        assertThat(result.message().getInt32(1)).isEqualTo(15);
        assertThat(result.message().getInt32(2)).isEqualTo(5);
    }

    @Test
    void testBidiStreamingChat() throws Exception {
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
     * The gRPC error shape over the wire: grpcio's abort arrives as a
     * trailers-only response (no body) — lego surfaces the status + the
     * percent-decoded message, with no response messages.
     */
    @Test
    void testErrorStatusInvalidArgument() throws Exception {
        var request = new ProtoMessage().setVarint(1, 1);

        var result = client.send(GrpcCallRequest.unary(FAIL, request, new Metadata()));

        assertThat(result.isOk()).isFalse();
        assertThat(result.status()).isEqualTo(GrpcStatus.INVALID_ARGUMENT);
        assertThat(result.statusMessage()).contains("boom interop");
        assertThat(result.responseMessages()).isEmpty();
    }

    /**
     * The {@code x-interop-trace} request header is DECODED by grpcio,
     * echoed into the trailing metadata, and DECODED by lego — the
     * HPACK new-name round trip for a gRPC custom header.
     */
    @Test
    void testMetadataEchoInTrailers() throws Exception {
        var metadata = new Metadata().put("x-interop-trace", "abc123");
        var request = new ProtoMessage().setVarint(1, 1).setVarint(2, 1);

        var result = client.send(GrpcCallRequest.unary(ADD, request, metadata));

        assertThat(result.isOk()).isTrue();
        assertThat(result.metadata().get("x-interop-trace")).isEqualTo("abc123");
    }

    /**
     * A path the reference's registry does not know gets UNIMPLEMENTED
     * (grpcio's method-not-found status) — the protocol core's not-found
     * path across the stack boundary.
     */
    @Test
    void testUnknownMethodIsUnimplemented() throws Exception {
        var method = MethodDescriptor.unary("interop.Calc", "Nope", ADD_REQ, ADD_RESP);
        var request = new ProtoMessage().setVarint(1, 0).setVarint(2, 0);

        var result = client.send(GrpcCallRequest.unary(method, request, new Metadata()));

        assertThat(result.isOk()).isFalse();
        assertThat(result.status()).isEqualTo(GrpcStatus.UNIMPLEMENTED);
    }
}
