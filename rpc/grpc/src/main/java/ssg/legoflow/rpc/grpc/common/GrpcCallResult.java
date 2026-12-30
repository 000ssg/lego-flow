package ssg.legoflow.rpc.grpc.common;

import ssg.legoflow.rpc.grpc.metadata.Metadata;
import ssg.legoflow.rpc.grpc.protobuf.ProtoMessage;
import ssg.legoflow.rpc.grpc.transport.GrpcStatus;
import java.util.List;
import java.util.Objects;

/**
 * The outcome of a gRPC call: the status (from the response trailers),
 * the response messages, and the custom metadata carried in the
 * response headers and trailers.
 *
 * <p>{@code metadata} is the MERGED view of the response headers and
 * the trailers (the HTTP/2 stream keeps one header block per stream and
 * the trailer frame appends to it): custom response headers and custom
 * trailing metadata are both visible here. The gRPC standard fields
 * ({@code grpc-status}, {@code grpc-message}, {@code content-type},
 * {@code te}, {@code grpc-encoding}, {@code grpc-timeout}, pseudo
 * headers) are excluded — the status fields have their own accessors.
 *
 * @param status           the gRPC status (OK or an error)
 * @param statusMessage    the (percent-decoded) {@code grpc-message}, or null
 * @param responseMessages the decoded response messages in receive order (empty on error)
 * @param metadata         the merged custom response headers + trailers (never null)
 */
public record GrpcCallResult(GrpcStatus status, String statusMessage,
                             List<ProtoMessage> responseMessages, Metadata metadata) {

    public GrpcCallResult {
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(responseMessages, "responseMessages must not be null");
        responseMessages = List.copyOf(responseMessages);
        Objects.requireNonNull(metadata, "metadata must not be null");
    }

    /** True if the call completed with {@link GrpcStatus#OK}. */
    public boolean isOk() {
        return !status.isError();
    }

    /**
     * The single response message of a UNARY or CLIENT_STREAMING call.
     *
     * @throws StatusException if the call failed or produced no message
     */
    public ProtoMessage message() {
        if (status.isError()) {
            throw new StatusException(status, statusMessage);
        }
        if (responseMessages.isEmpty()) {
            throw new StatusException(GrpcStatus.INTERNAL, "No response message received");
        }
        return responseMessages.getFirst();
    }

    /**
     * All response messages of a SERVER_STREAMING or BIDI_STREAMING
     * call, in receive order.
     *
     * @throws StatusException if the call failed
     */
    public List<ProtoMessage> messages() {
        if (status.isError()) {
            throw new StatusException(status, statusMessage);
        }
        return responseMessages;
    }
}
