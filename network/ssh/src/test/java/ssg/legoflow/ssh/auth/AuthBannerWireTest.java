package ssg.legoflow.ssh.auth;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.*;

/**
 * RFC 4252 section 8 auth banner wire format: encode emits message type 53
 * followed by the message and language strings, and decode is its inverse.
 */
class AuthBannerWireTest {

    @Test
    void encodeDecodeRoundTrip() {
        var banner = new AuthBanner("Authorized access only", "en");
        byte[] wire = banner.encode();
        assertThat(wire[0]).isEqualTo((byte) 53); // SSH_MSG_USERAUTH_BANNER

        var decoded = AuthBanner.decode(wire);
        assertThat(decoded.message()).isEqualTo("Authorized access only");
        assertThat(decoded.language()).isEqualTo("en");
    }

    @Test
    void ofFactoryUsesEmptyLanguage() {
        var banner = AuthBanner.of("hi there");
        byte[] wire = banner.encode();
        var decoded = AuthBanner.decode(wire);
        assertThat(decoded.message()).isEqualTo("hi there");
        assertThat(decoded.language()).isEmpty();
    }

    @Test
    void decodeRejectsWrongMessageType() {
        ByteBuffer buf = ByteBuffer.allocate(1 + 5 + 4);
        buf.put((byte) 51); // SSH_MSG_USERAUTH_QUERY, not 53
        ssg.legoflow.ssh.transport.SshTransportCodec.writeString(buf, "x");
        ssg.legoflow.ssh.transport.SshTransportCodec.writeString(buf, "");
        buf.flip();
        byte[] payload = new byte[buf.remaining()];
        buf.get(payload);

        assertThatThrownBy(() -> AuthBanner.decode(payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("USERAUTH_BANNER");
    }
}
