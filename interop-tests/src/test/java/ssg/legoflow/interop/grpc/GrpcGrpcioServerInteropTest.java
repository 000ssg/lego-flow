package ssg.legoflow.interop.grpc;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interoperability test: the Lego Flow gRPC <b>service branch</b>
 * ({@code GrpcServerService} + {@code GrpcServerChannelHandler} — the
 * manager-driven h2c TCP listener, the shared HTTP/2 framing/HPACK
 * layer, and the {@code GrpcServer} protocol core) in the SERVER role
 * against the reference gRPC client <b>grpcio</b> (grpcio 1.62.1, the
 * one-shot python client of the {@code grpcio-client-test} container).
 *
 * <p>Direction: the container-side client dials the lego origin on the
 * HOST ({@code host.docker.internal:51071} — the lego origin binds the
 * wildcard, so it is reachable from the container), runs the full
 * {@code interop.Calc} surface, asserts every result itself, and writes
 * the result file to the shared {@code interop-tests/results/} volume.
 * This test polls THAT FILE (pure filesystem — no docker CLI in the JVM)
 * and cross-checks the lego server's own call records: the python
 * client's "all OK" and the server-side "I saw these exact requests"
 * are the two independent halves of the wire-compatibility proof
 * (protobuf wire compat grpcio→lego, the four call types, the
 * trailers-only error, and the metadata echo — the {@code
 * x-interop-trace} request header decoded by lego and echoed into the
 * trailing metadata, where the python client reads it).
 *
 * <p>The contract is {@code interop-tests/docker/grpcio/interop.proto}
 * — the WIRE TRUTH the lego runtime descriptors below mirror exactly.
 *
 * <p><b>Load-tolerance budgets</b>: the result-file poll rides the 240 s
 * scale — it must OUTLAST the client's own 180 s connect-retry deadline,
 * which in turn must outlast the lego origin's bind delay (the client
 * starts at {@code compose up}, the origin binds at this test's class
 * init — gate + JVM startup + class init in between; the
 * client-outlasts-peer-budget rule). On a no-connection failure the
 * client writes its FAIL file at its deadline and the test reads it,
 * instead of giving up first; the client answers in seconds once the
 * lego origin is up.
 *
 * @since 0.1.0
 */
@Tag("interop-grpc")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GrpcGrpcioServerInteropTest {

    private static final int LEGO_ORIGIN_PORT =
            Integer.getInteger("interop.lego.grpc.port", 51071);
    private static final long RESULT_FILE_BUDGET_MS = 240_000;
    private static final Path RESULT_FILE = Path.of("results", "client-result.txt");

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
    private GrpcServerService server;
    /** The server-side call record: what the lego origin actually received. */
    private final ConcurrentLinkedQueue<String> recorded = new ConcurrentLinkedQueue<>();

    @BeforeAll
    void setUp() throws Exception {
        // A stale result file from a previous local run would be read as
        // this run's verdict — remove it before the client can write one.
        try {
            Files.deleteIfExists(RESULT_FILE);
        } catch (IOException ignored) {
        }

        ctx = new DefaultServiceContext(ServiceUser.anonymous());
        manager = new SelectableChannelManager(ctx, 8192, 50);
        ctx.setAttribute("channelManager", manager);
        manager.startEventLoop();

        var grpc = new GrpcServer();
        var service = calcService();
        grpc.registry().registerService(service);
        // Echo the x-interop-* request metadata into the TRAILING
        // metadata (the contract's symmetric echo path — the python
        // client reads it from call.trailing_metadata()).
        grpc.addInterceptor((method, md, call) -> {
            for (var k : md.keys()) {
                if (k.startsWith("x-interop-")) {
                    call.trailers().put(k, md.getAll(k).get(0));
                }
            }
            return call;
        });
        grpc.registry().registerUnaryHandler(ADD.path(), (req, md) -> {
            recorded.add("Add:" + req.getInt32(1) + "," + req.getInt32(2));
            return new ProtoMessage().setVarint(1, req.getInt32(1) + req.getInt32(2));
        });
        grpc.registry().registerServerStreamingHandler(ECHO_CHUNKS.path(), (req, md, sink) -> {
            recorded.add("EchoChunks:" + req.getInt32(1));
            for (int i = 1; i <= req.getInt32(1); i++) {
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
            recorded.add("Sum:" + requests.size() + ":" + total);
            return new ProtoMessage().setVarint(1, total).setVarint(2, requests.size());
        });
        grpc.registry().registerBidiStreamingHandler(CHAT.path(), (requests, md, sink) -> {
            recorded.add("Chat:" + requests.size());
            for (var m : requests) {
                sink.accept(new ProtoMessage().setString(1, "echo:" + m.getString(1)));
            }
        });
        grpc.registry().registerUnaryHandler(FAIL.path(), (req, md) -> {
            recorded.add("Fail");
            throw new StatusException(GrpcStatus.INVALID_ARGUMENT, "boom interop");
        });

        // WILDCARD bind: the python client reaches the origin from
        // INSIDE its container via host.docker.internal (the http3
        // caddy-edge precedent — the lego origin must be outside the
        // container's loopback).
        server = GrpcServerService.builder("0.0.0.0", LEGO_ORIGIN_PORT, grpc)
                .name("interop-lego-grpc-origin")
                .build();
        server.connect(ctx);
    }

    private ServiceDescriptor calcService() {
        return ServiceDescriptor.builder("interop.Calc")
                .addMethod(ADD)
                .addMethod(ECHO_CHUNKS)
                .addMethod(SUM)
                .addMethod(CHAT)
                .addMethod(FAIL)
                .build();
    }

    @Test
    void testGrpcioClientAgainstLegoServer() throws Exception {
        // Poll the shared result file: the container-side client writes
        // it when it finishes (OK/FAIL + per-scenario lines).
        var deadline = System.currentTimeMillis() + RESULT_FILE_BUDGET_MS;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(RESULT_FILE)) {
                break;
            }
            Thread.sleep(200);
        }

        var body = Files.readString(RESULT_FILE, StandardCharsets.UTF_8);
        var lines = body.lines().toList();

        // The client's own verdict: every scenario must have passed.
        assertThat(lines.get(0))
                .as("grpcio client verdict:\n" + body)
                .startsWith("OK 6/6");

        // The server's independent half: it saw exactly the six calls,
        // with the request fields the client sent (the wire compat in
        // the grpcio -> lego direction, per call).
        assertThat(server.getRequestCount()).isEqualTo(6);
        var seen = new ArrayList<>(recorded);
        assertThat(seen).containsExactlyInAnyOrder(
                "Add:2,3",
                "EchoChunks:3",
                "Sum:5:15",
                "Chat:3",
                "Fail",
                "Add:1,1");
    }

    @AfterAll
    void tearDown() {
        if (server != null) {
            try { server.disconnect(ctx); } catch (Exception ignored) {}
        }
        if (manager != null) {
            manager.stopEventLoop();
            manager.close();
        }
    }
}
