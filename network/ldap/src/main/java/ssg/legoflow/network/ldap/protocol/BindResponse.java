package ssg.legoflow.network.ldap.protocol;

/**
 * LDAP Bind Response (APPLICATION 1) as defined in RFC 4511 Section 4.2.2.
 *
 * <pre>{@code
 * BindResponse ::= [APPLICATION 1] SEQUENCE {
 *     COMPONENTS OF LDAPResult,
 *     serverSaslCreds [7] OCTET STRING OPTIONAL
 * }
 * }</pre>
 *
 * @param result          the LDAP result
 * @param serverSaslCreds optional server SASL credentials (null if none)
 * @since 0.1.0
 */
public record BindResponse(
        LdapResult result,
        byte[] serverSaslCreds
) implements LdapProtocolOp {

    /** APPLICATION tag number for BindResponse. */
    public static final int TAG = 1;

    // Content-based equality (record default compares byte[] by reference)
    @Override
    public boolean equals(Object o) {
        return o instanceof BindResponse e
                && java.util.Objects.equals(result, e.result)
                && java.util.Arrays.equals(serverSaslCreds, e.serverSaslCreds);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(result, java.util.Arrays.hashCode(serverSaslCreds));
    }

    @Override
    public int tagNumber() {
        return TAG;
    }

    /**
     * Creates a successful bind response.
     *
     * @return the bind response
     */
    public static BindResponse success() {
        return new BindResponse(LdapResult.success(), null);
    }

    /**
     * Creates a bind response with the given result.
     *
     * @param result the LDAP result
     * @return the bind response
     */
    public static BindResponse of(LdapResult result) {
        return new BindResponse(result, null);
    }
}
