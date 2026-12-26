package ssg.legoflow.network.snmp.protocol;

import java.util.Arrays;

/**
 * SNMPv3 scoped PDU as defined in RFC 3412.
 *
 * <p>A scoped PDU contains a context engine ID, context name, and the
 * actual PDU data. The context identifies which MIB data the PDU refers to.
 *
 * @param contextEngineId the context engine ID (identifies the entity)
 * @param contextName     the context name (identifies the MIB view)
 * @param pdu             the actual PDU (null when {@code encryptedData} is set)
 * @param encryptedData   the privacy-encrypted scoped data (RFC 3414 §5.3) —
 *                        when non-null the {@code data} field on the wire is
 *                        this ciphertext OCTET STRING and {@code pdu} is null
 * @since 0.1.0
 */
public record ScopedPdu(byte[] contextEngineId, String contextName, SnmpPdu pdu,
                        byte[] encryptedData) {

    /**
     * Creates a ScopedPdu with validation and defensive copy.
     *
     * @param contextEngineId the context engine ID (must not be null)
     * @param contextName     the context name (must not be null, may be empty)
     * @param pdu             the PDU (exactly one of {@code pdu} / {@code encryptedData})
     * @param encryptedData   the encrypted scoped data, or null
     */
    public ScopedPdu {
        if (contextEngineId == null) {
            throw new IllegalArgumentException("Context engine ID must not be null");
        }
        if (contextName == null) {
            throw new IllegalArgumentException("Context name must not be null");
        }
        if (pdu == null && encryptedData == null) {
            throw new IllegalArgumentException("PDU and encrypted data: exactly one required");
        }
        if (pdu != null && encryptedData != null) {
            throw new IllegalArgumentException("PDU and encrypted data are mutually exclusive");
        }
        contextEngineId = contextEngineId.clone();
        if (encryptedData != null) {
            encryptedData = encryptedData.clone();
        }
    }

    /** Plain (unencrypted) scoped PDU. */
    public ScopedPdu(byte[] contextEngineId, String contextName, SnmpPdu pdu) {
        this(contextEngineId, contextName, pdu, null);
    }

    /**
     * Privacy-encrypted scoped PDU (RFC 3414 §5.3): the data field carries
     * the ciphertext, the PDU is not present until decryption.
     *
     * @param contextEngineId the context engine ID
     * @param contextName     the context name
     * @param encryptedData   the ciphertext
     * @return the encrypted scoped PDU
     */
    public static ScopedPdu encrypted(byte[] contextEngineId, String contextName,
                                      byte[] encryptedData) {
        return new ScopedPdu(contextEngineId, contextName, null, encryptedData);
    }

    /** True when the data field is privacy-encrypted ciphertext. */
    public boolean isEncrypted() {
        return encryptedData != null;
    }

    /** Returns a copy of the encrypted data (null when unencrypted). */
    @Override
    public byte[] encryptedData() {
        return encryptedData != null ? encryptedData.clone() : null;
    }

    /**
     * Returns a copy of the context engine ID.
     *
     * @return copy of the context engine ID
     */
    @Override
    public byte[] contextEngineId() {
        return contextEngineId.clone();
    }

    /**
     * Creates a ScopedPdu with empty context.
     *
     * @param pdu the PDU
     * @return the scoped PDU with empty context
     */
    public static ScopedPdu of(SnmpPdu pdu) {
        return new ScopedPdu(new byte[0], "", pdu);
    }

    /**
     * Creates a ScopedPdu with the given context engine ID and PDU.
     *
     * @param contextEngineId the context engine ID
     * @param pdu             the PDU
     * @return the scoped PDU
     */
    public static ScopedPdu of(byte[] contextEngineId, SnmpPdu pdu) {
        return new ScopedPdu(contextEngineId, "", pdu);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ScopedPdu other
                && Arrays.equals(contextEngineId, other.contextEngineId)
                && contextName.equals(other.contextName)
                && java.util.Objects.equals(pdu, other.pdu)
                && Arrays.equals(encryptedData, other.encryptedData);
    }

    @Override
    public int hashCode() {
        int h = Arrays.hashCode(contextEngineId);
        h = 31 * h + contextName.hashCode();
        h = 31 * h + (pdu != null ? pdu.hashCode() : Arrays.hashCode(encryptedData));
        return h;
    }
}
