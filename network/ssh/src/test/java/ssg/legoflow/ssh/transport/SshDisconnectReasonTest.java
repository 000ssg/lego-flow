package ssg.legoflow.ssh.transport;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

/**
 * RFC 4253 section 11 disconnect reason codes: every constant carries its
 * numeric wire code, codes are unique, and {@link SshDisconnectReason#fromCode}
 * round-trips.
 */
class SshDisconnectReasonTest {

    @Test
    void everyConstantCarriesItsRfcCode() {
        assertThat(SshDisconnectReason.HOST_NOT_ALLOWED_TO_CONNECT.code()).isEqualTo(1);
        assertThat(SshDisconnectReason.PROTOCOL_ERROR.code()).isEqualTo(2);
        assertThat(SshDisconnectReason.KEY_EXCHANGE_FAILED.code()).isEqualTo(3);
        assertThat(SshDisconnectReason.RESERVED.code()).isEqualTo(4);
        assertThat(SshDisconnectReason.HOST_KEY_VERIFICATION_FAILED.code()).isEqualTo(5);
        assertThat(SshDisconnectReason.MAC_ERROR.code()).isEqualTo(6);
        assertThat(SshDisconnectReason.COMPRESSION_ERROR.code()).isEqualTo(7);
        assertThat(SshDisconnectReason.SERVICE_NOT_AVAILABLE.code()).isEqualTo(8);
        assertThat(SshDisconnectReason.VERSION_NOT_SUPPORTED.code()).isEqualTo(9);
        assertThat(SshDisconnectReason.HOST_KEY_NOT_VERIFIED.code()).isEqualTo(10);
        assertThat(SshDisconnectReason.CONNECTION_CLOSED.code()).isEqualTo(11);
        assertThat(SshDisconnectReason.INITIALISATION_FAILED.code()).isEqualTo(12);
        assertThat(SshDisconnectReason.TOO_MANY_AUTH_FAILURES.code()).isEqualTo(13);
        assertThat(SshDisconnectReason.USER_NOT_AUTHORISED.code()).isEqualTo(14);
        assertThat(SshDisconnectReason.PACKET_LENGTH_BAD.code()).isEqualTo(15);
        assertThat(SshDisconnectReason.KEY_EXCHANGE_FAILED_2.code()).isEqualTo(16);
        assertThat(SshDisconnectReason.SSH_MESSAGE_TYPE_OUT_OF_SEQUENCE.code()).isEqualTo(17);
        assertThat(SshDisconnectReason.KEY_MATERIAL_EXPIRED.code()).isEqualTo(18);
        assertThat(SshDisconnectReason.QUOTA_EXCEEDED.code()).isEqualTo(19);
        assertThat(SshDisconnectReason.KEY_EXCHANGE_FORCED.code()).isEqualTo(20);
        assertThat(SshDisconnectReason.CONNECTION_CLOSED_BY_APPLICATION.code()).isEqualTo(21);
        assertThat(SshDisconnectReason.TOO_MANY_CONNECTIONS.code()).isEqualTo(22);
        assertThat(SshDisconnectReason.AUTHENTICATION_CANCELLED_BY_USER.code()).isEqualTo(23);
        assertThat(SshDisconnectReason.NO_MORE_AUTH_METHODS_AVAILABLE.code()).isEqualTo(24);
        assertThat(SshDisconnectReason.INVALID_CREDENTIALS.code()).isEqualTo(25);
        assertThat(SshDisconnectReason.ADMINISTRATIVE_PROHIBITION.code()).isEqualTo(26);
    }

    @Test
    void codesAreUniqueAndFromCodeRoundTrips() {
        var values = SshDisconnectReason.values();
        var codes = new HashSet<Integer>();
        for (var reason : values) {
            assertThat(codes.add(reason.code()))
                    .as("duplicate code %d", reason.code()).isTrue();
            assertThat(SshDisconnectReason.fromCode(reason.code()))
                    .as("fromCode(%d)", reason.code()).isSameAs(reason);
        }
    }

    @Test
    void fromCodeReturnsNullForUnknownCodes() {
        assertThat(SshDisconnectReason.fromCode(0)).isNull();
        assertThat(SshDisconnectReason.fromCode(27)).isNull();
        assertThat(SshDisconnectReason.fromCode(999)).isNull();
        assertThat(SshDisconnectReason.fromCode(-1)).isNull();
    }
}
