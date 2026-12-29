package ssg.legoflow.rpc.grpc.common;

import ssg.legoflow.rpc.grpc.metadata.Metadata;
import ssg.legoflow.rpc.grpc.protobuf.ProtoMessage;
import java.util.List;
import java.util.Objects;

/**
 * A gRPC call in wire-independent form: the method to invoke, the
 * request messages (one for UNARY / SERVER_STREAMING, several for
 * CLIENT_STREAMING / BIDI_STREAMING), and the request metadata carried
 * in the HTTP/2 headers.
 *
 * <p>The socket-branch {@code GrpcClientService} encodes this over a
 * real h2c connection; the in-memory branch (loopback
 * {@code GrpcChannel}) serves the same shape through
 * {@code GrpcServer.processRequest}.
 *
 * @param method          the method descriptor (full path, call type, request/response schemas)
 * @param requestMessages the request messages in send order (never null, may be empty)
 * @param metadata        request headers beyond the gRPC standard set (may be null)
 */
public record GrpcCallRequest(MethodDescriptor method, List<ProtoMessage> requestMessages, Metadata metadata) {

    public GrpcCallRequest {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(requestMessages, "requestMessages must not be null");
        requestMessages = List.copyOf(requestMessages);
    }

    /** A single-request call (UNARY or SERVER_STREAMING). */
    public static GrpcCallRequest unary(MethodDescriptor method, ProtoMessage request, Metadata metadata) {
        return new GrpcCallRequest(method, List.of(request), metadata);
    }

    /** A multi-request call (CLIENT_STREAMING or BIDI_STREAMING). */
    public static GrpcCallRequest messages(MethodDescriptor method, List<ProtoMessage> requests, Metadata metadata) {
        return new GrpcCallRequest(method, requests, metadata);
    }

    /** The single request of a single-request call (unary, server streaming). */
    public ProtoMessage singleRequest() {
        if (requestMessages.size() != 1) {
            throw new IllegalStateException(
                    "expected exactly one request message, got " + requestMessages.size());
        }
        return requestMessages.getFirst();
    }
}
