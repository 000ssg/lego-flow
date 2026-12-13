package ssg.legoflow.upnp.gena;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.Closeable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
/**
 * Server side of the GENA event subscription protocol (UPnP UDA section 2.9).
 *
 * <p>One instance is one service event endpoint: it accepts SUBSCRIBE and
 * UNSUBSCRIBE requests (including RENEW — a SUBSCRIBE carrying a SID),
 * issues session IDs, and delivers property-change notifications to the
 * subscriber callback URLs via HTTP NOTIFY.
 *
 * <p>The raw HTTP handling is owned by the device HTTP host
 * ({@code UpnpDeviceHttpServer}): it calls {@link #handle(String, Map)} for
 * SUBSCRIBE/UNSUBSCRIBE and writes the returned status line and headers.
 * Outbound NOTIFY requests are sent with the JDK HTTP client, whose custom
 * method support carries the non-standard NOTIFY verb.
 *
 * <p>This class is thread-safe.
 *
 * @since 0.1.0
 */
public final class GenaEventServer implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(GenaEventServer.class);

    /**
     * An active event subscription.
     *
     * @param sid          the session ID issued at subscribe time
     * @param callbackUrl  the subscriber callback URL (angle brackets stripped)
     * @param timeoutSeconds the granted subscription timeout in seconds
     * @since 0.1.0
     */
    public record Subscription(String sid, String callbackUrl, long timeoutSeconds) {
    }

    /**
     * The raw HTTP result of a GENA request: status code and response headers,
     * always an empty body (per UDA, SUBSCRIBE/UNSUBSCRIBE responses carry no body).
     *
     * @param status  the HTTP status code
     * @param headers the response headers to write (SID, TIMEOUT, ...)
     * @since 0.1.0
     */
    public record GenaResponse(int status, Map<String, String> headers) {

        /** Creates a 200 OK response with the given headers. */
        public static GenaResponse ok(Map<String, String> headers) {
            return new GenaResponse(200, Map.copyOf(headers));
        }

        /** Creates a 400 Bad Request response. */
        public static GenaResponse badRequest() {
            return new GenaResponse(400, Map.of());
        }

        /** Creates a 405 Method Not Allowed response. */
        public static GenaResponse methodNotAllowed() {
            return new GenaResponse(405, Map.of("Allow", "SUBSCRIBE, UNSUBSCRIBE"));
        }

        /** Creates a 412 Precondition Failed response (unknown/invalid SID). */
        public static GenaResponse preconditionFailed() {
            return new GenaResponse(412, Map.of());
        }
    }

    private final HttpClient notifyClient;
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> sequenceCounters = new ConcurrentHashMap<>();

    /**
     * Creates a new GENA event server with no active subscriptions.
     *
     * @since 0.1.0
     */
    public GenaEventServer() {
        this.notifyClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Handles a GENA request (SUBSCRIBE or UNSUBSCRIBE) arriving at this
     * service's event endpoint.
     *
     * @param method  the HTTP method (SUBSCRIBE, UNSUBSCRIBE)
     * @param headers the request headers (case-insensitive keys)
     * @return the raw HTTP response to write
     * @since 0.1.0
     */
    public GenaResponse handle(String method, Map<String, String> headers) {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(headers, "headers must not be null");
        return switch (method) {
            case "SUBSCRIBE" -> handleSubscribe(headers);
            case "UNSUBSCRIBE" -> handleUnsubscribe(headers);
            default -> GenaResponse.methodNotAllowed();
        };
    }

    private GenaResponse handleSubscribe(Map<String, String> headers) {
        var sid = header(headers, GenaConstants.HEADER_SID);

        // RENEW: SUBSCRIBE carrying a SID extends the existing subscription
        if (sid != null) {
            var existing = subscriptions.get(sid);
            if (existing == null) {
                LOG.debug("RENEW rejected, unknown SID={}", sid);
                return GenaResponse.preconditionFailed();
            }
            var timeout = parseTimeoutHeader(headers);
            var renewed = new Subscription(sid, existing.callbackUrl(), timeout);
            subscriptions.put(sid, renewed);
            LOG.debug("Renewed subscription SID={} timeout={}s", sid, timeout);
            return GenaResponse.ok(Map.of(
                    GenaConstants.HEADER_SID, sid,
                    GenaConstants.HEADER_TIMEOUT, GenaConstants.formatTimeout(timeout)));
        }

        // NEW: CALLBACK is mandatory per UDA
        var callback = header(headers, GenaConstants.HEADER_CALLBACK);
        if (callback == null || callback.isBlank()) {
            LOG.debug("SUBSCRIBE rejected, missing CALLBACK header");
            return GenaResponse.badRequest();
        }
        var callbackUrl = stripAngleBrackets(callback.trim());
        if (callbackUrl.isBlank()) {
            return GenaResponse.badRequest();
        }
        var timeout = parseTimeoutHeader(headers);
        var newSid = "uuid:" + UUID.randomUUID();
        subscriptions.put(newSid, new Subscription(newSid, callbackUrl, timeout));
        LOG.info("Subscribed {} (SID={}) timeout={}s", callbackUrl, newSid, timeout);
        return GenaResponse.ok(Map.of(
                GenaConstants.HEADER_SID, newSid,
                GenaConstants.HEADER_TIMEOUT, GenaConstants.formatTimeout(timeout)));
    }

    private GenaResponse handleUnsubscribe(Map<String, String> headers) {
        var sid = header(headers, GenaConstants.HEADER_SID);
        if (sid == null || subscriptions.remove(sid) == null) {
            LOG.debug("UNSUBSCRIBE rejected, unknown SID={}", sid);
            return GenaResponse.preconditionFailed();
        }
        sequenceCounters.remove(sid);
        LOG.info("Unsubscribed {}", sid);
        return GenaResponse.ok(Map.of());
    }

    /**
     * Publishes a property-change notification to every active subscription
     * of this service: an HTTP NOTIFY with the {@code EventMessage} XML body
     * is sent to each subscriber's callback URL on a virtual thread.
     *
     * @param changedVariables the changed state variables
     * @since 0.1.0
     */
    public void publish(Map<String, String> changedVariables) {
        Objects.requireNonNull(changedVariables, "changedVariables must not be null");
        for (var subscription : subscriptions.values()) {
            var seq = sequenceCounters
                    .computeIfAbsent(subscription.sid(), k -> new AtomicLong(0))
                    .incrementAndGet();
            var message = new EventMessage(subscription.sid(), seq, changedVariables);
            var body = message.toXml().getBytes(StandardCharsets.UTF_8);
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(subscription.callbackUrl()))
                    .method("NOTIFY", HttpRequest.BodyPublishers.ofByteArray(body))
                    .header("Content-Type", "text/xml; charset=\"utf-8\"")
                    .header(GenaConstants.HEADER_SID, subscription.sid())
                    .header(GenaConstants.HEADER_SEQ, String.valueOf(seq))
                    .header(GenaConstants.HEADER_NTS, GenaConstants.NTS_PROPCHANGE)
                    .build();
            Thread.ofVirtual().name("gena-notify-" + subscription.sid()).start(() -> {
                try {
                    var response = notifyClient.send(request, HttpResponse.BodyHandlers.discarding());
                    if (response.statusCode() != 200) {
                        LOG.debug("NOTIFY to {} answered {}", subscription.callbackUrl(),
                                response.statusCode());
                    }
                } catch (Exception e) {
                    LOG.debug("NOTIFY delivery to {} failed: {}",
                            subscription.callbackUrl(), e.getMessage());
                }
            });
        }
    }

    /**
     * Returns an unmodifiable snapshot of the active subscriptions.
     *
     * @return a map of SID to subscription
     * @since 0.1.0
     */
    public Map<String, Subscription> getSubscriptions() {
        return Map.copyOf(subscriptions);
    }

    @Override
    public void close() {
        subscriptions.clear();
        sequenceCounters.clear();
        LOG.debug("GENA event server closed");
    }

    private static String header(Map<String, String> headers, String name) {
        var value = headers.get(name);
        if (value != null) {
            return value;
        }
        // Header lookups are case-insensitive per HTTP; the host hands over
        // case-preserved keys, so fall back to a case-insensitive scan.
        for (var entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static long parseTimeoutHeader(Map<String, String> headers) {
        var value = header(headers, GenaConstants.HEADER_TIMEOUT);
        if (value == null) {
            return GenaConstants.DEFAULT_TIMEOUT_SECONDS;
        }
        return GenaConstants.parseTimeout(value);
    }

    /** Strips the angle brackets from a CALLBACK header value ("<url>" → "url"). */
    private static String stripAngleBrackets(String value) {
        if (value.startsWith("<") && value.endsWith(">")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
