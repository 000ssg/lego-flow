package ssg.legoflow.ssh.auth;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.nio.ByteBuffer;
import java.security.Signature;

import static org.assertj.core.api.Assertions.*;

/**
 * RFC 4252 section 7 publickey authentication: the signed data is
 * session_id || string("user-auth-request" placeholder: msg 50 || username
 * || service || "publickey" || bool true || key alg || public key), and the
 * signature must verify with JCA against the pair's public key — an
 * independent check of the blob the client signs, not a re-encode.
 */
class PublicKeyAuthTest {

    private static final byte[] SESSION_ID = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};

    @Test
    void constructorRejectsNulls() {
        var kp = SshKeyPair.generate(new Ed25519());
        assertThatThrownBy(() -> new PublicKeyAuth(null, SESSION_ID))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new PublicKeyAuth(kp, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void methodMetadata() {
        var method = new PublicKeyAuth(SshKeyPair.generate(new Ed25519()), SESSION_ID);
        assertThat(method.methodName()).isEqualTo("publickey");
        assertThat(method.isInteractive()).isFalse();
    }

    @Test
    void requestLayoutAndSignatureVerify() throws Exception {
        SshKeyPair kp = SshKeyPair.generate(new Ed25519());
        var method = new PublicKeyAuth(kp, SESSION_ID);
        byte[] request = method.encodeRequest("alice", "ssh-connection");

        ByteBuffer buf = ByteBuffer.wrap(request);
        assertThat(buf.get()).isEqualTo((byte) 50); // SSH_MSG_USERAUTH_REQUEST
        assertThat(SshTransportCodec.readString(buf)).isEqualTo("alice");
        assertThat(SshTransportCodec.readString(buf)).isEqualTo("ssh-connection");
        assertThat(SshTransportCodec.readString(buf)).isEqualTo("publickey");
        assertThat(SshTransportCodec.readBoolean(buf)).isTrue();
        assertThat(SshTransportCodec.readString(buf)).isEqualTo(kp.algorithm());
        byte[] publicKeyBlob = SshTransportCodec.readBinary(buf);
        assertThat(publicKeyBlob).isEqualTo(kp.publicKeyBlob());
        byte[] signature = SshTransportCodec.readBinary(buf);
        assertThat(signature).isNotEmpty();
        assertThat(buf.remaining()).isZero();

        // the signature blob is SSH-wrapped: string(alg) || string(raw sig)
        ByteBuffer sigBuf = ByteBuffer.wrap(signature);
        int typeLen = sigBuf.getInt();
        byte[] type = new byte[typeLen];
        sigBuf.get(type);
        assertThat(new String(type)).isEqualTo("ssh-ed25519");
        int sigLen = sigBuf.getInt();
        byte[] rawSignature = new byte[sigLen];
        sigBuf.get(rawSignature);
        assertThat(rawSignature).hasSize(64);

        // Rebuild the signed data exactly as RFC 4252 §7 specifies and verify
        // it with the JCA provider — independent of the client's encoding.
        ByteBuffer signData = ByteBuffer.allocate(4096);
        SshTransportCodec.writeBinary(signData, SESSION_ID);
        signData.put((byte) 50);
        SshTransportCodec.writeString(signData, "alice");
        SshTransportCodec.writeString(signData, "ssh-connection");
        SshTransportCodec.writeString(signData, "publickey");
        SshTransportCodec.writeBoolean(signData, true);
        SshTransportCodec.writeString(signData, kp.algorithm());
        SshTransportCodec.writeBinary(signData, publicKeyBlob);
        signData.flip();
        byte[] toSign = new byte[signData.remaining()];
        signData.get(toSign);

        Signature sig = Signature.getInstance("Ed25519");
        sig.initVerify(kp.javaKeyPair().getPublic());
        sig.update(toSign);
        assertThat(sig.verify(rawSignature)).isTrue();

        // and it must NOT verify against tampered data
        toSign[toSign.length - 1] ^= 0x01;
        Signature sig2 = Signature.getInstance("Ed25519");
        sig2.initVerify(kp.javaKeyPair().getPublic());
        sig2.update(toSign);
        assertThat(sig2.verify(rawSignature)).isFalse();
    }
}
