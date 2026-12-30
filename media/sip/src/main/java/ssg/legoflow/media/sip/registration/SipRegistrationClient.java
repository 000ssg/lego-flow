package ssg.legoflow.media.sip.registration;

import ssg.legoflow.media.sip.header.ViaHeader;
import ssg.legoflow.media.sip.protocol.SipMethod;
import ssg.legoflow.media.sip.protocol.SipRequest;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
/**
 * SIP registration client per RFC 3261 section 10.2.
 *
 * <p>Builds REGISTER requests for initial registration, refresh, and
 * unregistration. Tracks Call-ID and CSeq for the registration sequence.
 *
 * <p>Per RFC 3261 section 18.2.1 every request carries a Via header; the
 * branch parameter MUST be unique per client transaction (section 17.1.2) —
 * a reused branch with a different CSeq is rejected by compliant
 * implementations (Asterisk/pjsip answers 400 "Retransmission with
 * different CSeq"). Clients created with a via prefix add a fresh branch
 * to every request.
 *
 * @since 0.1.0
 */
public final class SipRegistrationClient {

    private final String registrarUri;
    private final String aor;
    private final String contactUri;
    private final String viaPrefix;
    private final String callId;
    private final String fromTag;
    private final AtomicLong cseq;

    /**
     * Creates a registration client.
     *
     * @param registrarUri the registrar URI (e.g., "sip:registrar.example.com")
     * @param aor          the Address-of-Record to register
     * @param contactUri   the Contact URI (where to reach this UA)
     * @since 0.1.0
     */
    public SipRegistrationClient(String registrarUri, String aor, String contactUri) {
        this(registrarUri, aor, contactUri, null);
    }

    /**
     * Creates a registration client that adds a Via header to every request.
     *
     * @param registrarUri the registrar URI (e.g., "sip:registrar.example.com")
     * @param aor          the Address-of-Record to register
     * @param contactUri   the Contact URI (where to reach this UA)
     * @param viaPrefix    the Via header prefix —
     *                     {@code "<protocol>/<transport> <host>:<port>"}
     *                     (e.g., {@code "SIP/2.0/UDP 127.0.0.1:39001"}) —
     *                     a fresh branch is appended per request
     * @since 0.1.0
     */
    public SipRegistrationClient(String registrarUri, String aor, String contactUri, String viaPrefix) {
        this.registrarUri = Objects.requireNonNull(registrarUri, "registrarUri");
        this.aor = Objects.requireNonNull(aor, "aor");
        this.contactUri = Objects.requireNonNull(contactUri, "contactUri");
        this.viaPrefix = viaPrefix;
        this.callId = UUID.randomUUID().toString();
        // One From tag per registration sequence (RFC 3261 8.1.1): the
        // registrar correlates refreshes/unregistrations with it.
        this.fromTag = generateTag();
        this.cseq = new AtomicLong(0);
    }

    /**
     * Builds a REGISTER request for initial registration.
     *
     * @param expires the registration expiration in seconds
     * @return the REGISTER request
     * @since 0.1.0
     */
    public SipRequest register(int expires) {
        var builder = SipRequest.builder(SipMethod.REGISTER, registrarUri)
                .from("<" + aor + ">;tag=" + fromTag)
                .to("<" + aor + ">")
                .callId(callId)
                .cseq(cseq.incrementAndGet(), SipMethod.REGISTER)
                .maxForwards(70)
                .contact("<" + contactUri + ">")
                .expires(expires)
                .userAgent("LegoFlow-SIP/1.0");
        if (viaPrefix != null) {
            // A fresh branch per request: branch identifies the client
            // transaction (RFC 3261 17.1.2) and MUST NOT be reused.
            builder.via(viaPrefix + ";branch=" + generateBranch());
        }
        return builder.build();
    }

    /**
     * Builds a REGISTER request for unregistration (expires=0).
     *
     * @return the unregister request
     * @since 0.1.0
     */
    public SipRequest unregister() {
        return register(0);
    }

    /**
     * Returns the Call-ID used for this registration sequence.
     *
     * @return the Call-ID
     * @since 0.1.0
     */
    public String callId() {
        return callId;
    }

    /**
     * Returns the current CSeq value.
     *
     * @return the CSeq
     * @since 0.1.0
     */
    public long currentCSeq() {
        return cseq.get();
    }

    private String generateTag() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Generates a branch parameter (RFC 3261 8.1.1.7): the magic cookie
     * prefix plus a random token.
     *
     * @return the branch value
     */
    private String generateBranch() {
        return ViaHeader.BRANCH_MAGIC_COOKIE + UUID.randomUUID().toString().substring(0, 12);
    }
}
