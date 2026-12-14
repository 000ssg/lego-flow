package ssg.legoflow.ssh.agent;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.hostkey.Ed25519;
import ssg.legoflow.ssh.hostkey.SshKeyPair;
import ssg.legoflow.ssh.transport.SshTransport;
import ssg.legoflow.ssh.transport.SshTransportCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

/**
 * Drives {@link AgentForwardingChannel#onData(byte[])} against a real
 * (cleartext-phase) {@link SshTransport} whose output is captured: agent
 * requests arrive fragmented across channel data messages, are reassembled,
 * dispatched to the local {@link SshAgent}, and the responses come back as
 * framed SSH channel-data packets. A malformed agent message must produce
 * an SSH_AGENT_FAILURE, not a dead channel.
 */
class AgentForwardingChannelE2ETest {

    /** Appending output stream — SshTransport only ever writes + flushes. */
    private static final class CapturingOut extends OutputStream {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        @Override public void write(int b) { buffer.write(b); }
        @Override public void write(byte[] b, int off, int len) { buffer.write(b, off, len); }
        @Override public void flush() { }
    }

    private static final class Harness {
        final CapturingOut out = new CapturingOut();
        final SshAgent agent = new SshAgent();
        final AgentForwardingChannel channel;

        Harness() throws IOException {
            var transport = new SshTransport(new ByteArrayInputStream(new byte[0]), out, null, false);
            channel = new AgentForwardingChannel(0, transport, agent);
            channel.setOpen();
            channel.setRemoteId(1);
            // what the peer's CHANNEL_OPEN_CONFIRMATION would have carried
            channel.windowManager().setRemoteWindow(1 << 20);
        }

        /** Decodes every captured SSH packet and returns the agent messages inside them. */
        SshAgentMessage[] agentResponses() {
            byte[] wire = out.buffer.toByteArray();
            if (wire.length == 0) return new SshAgentMessage[0];
            var codec = new SshTransportCodec();
            var msgs = new java.util.ArrayList<SshAgentMessage>();
            int off = 0;
            while (off < wire.length) {
                // cleartext packet: [pktLen:4][padLen][body][padding]
                int pktLen = ByteBuffer.wrap(wire, off, 4).getInt();
                byte[] packet = new byte[4 + pktLen];
                System.arraycopy(wire, off, packet, 0, packet.length);
                off += packet.length;

                // decoded body is the CHANNEL_DATA message: [94][recipient][len][data]
                ByteBuffer payload = ByteBuffer.wrap(codec.decode(packet));
                assertThat(payload.get()).isEqualTo((byte) 94); // SSH_MSG_CHANNEL_DATA
                int recipient = payload.getInt();
                assertThat(recipient).isEqualTo(1);
                int dataLen = payload.getInt();
                byte[] data = new byte[dataLen];
                payload.get(data);
                msgs.add(SshAgentCodec.decode(data));
            }
            return msgs.toArray(new SshAgentMessage[0]);
        }
    }

    private static byte[] agentRequest(SshAgentMessage msg) {
        return SshAgentCodec.encode(msg); // 4-byte length prefix + message
    }

    @Test
    void requestIdentitiesRoundTrips() throws Exception {
        var h = new Harness();
        SshKeyPair kp = SshKeyPair.generate(new Ed25519());
        h.agent.addIdentity(kp, "test-key");

        h.channel.onData(agentRequest(new SshAgentMessage.RequestIdentities()));

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(1);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.IdentitiesAnswer.class);
        var answer = (SshAgentMessage.IdentitiesAnswer) responses[0];
        assertThat(answer.identities()).hasSize(1);
        assertThat(answer.identities().get(0).comment()).isEqualTo("test-key");
        assertThat(answer.identities().get(0).publicKeyBlob()).isEqualTo(kp.publicKeyBlob());
    }

    @Test
    void signRequestReturnsSignature() throws Exception {
        var h = new Harness();
        SshKeyPair kp = SshKeyPair.generate(new Ed25519());
        h.agent.addIdentity(kp, "signing-key");

        byte[] data = "sign me".getBytes();
        h.channel.onData(agentRequest(
                new SshAgentMessage.SignRequest(kp.publicKeyBlob(), data, 0)));

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(1);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.SignResponse.class);
        var sig = (SshAgentMessage.SignResponse) responses[0];
        assertThat(sig.signature()).isNotEmpty();

        // the response carries the SSH-wrapped signature: string(alg) || string(raw)
        ByteBuffer sigBuf = ByteBuffer.wrap(sig.signature());
        int typeLen = sigBuf.getInt();
        byte[] type = new byte[typeLen];
        sigBuf.get(type);
        assertThat(new String(type)).isEqualTo("ssh-ed25519");
        int sigLen = sigBuf.getInt();
        byte[] raw = new byte[sigLen];
        sigBuf.get(raw);

        // the agent's signature must verify against the identity's public key
        var verifier = java.security.Signature.getInstance("Ed25519");
        verifier.initVerify(kp.javaKeyPair().getPublic());
        verifier.update(data);
        assertThat(verifier.verify(raw)).isTrue();
    }

    @Test
    void unknownKeySignRequestYieldsFailure() throws Exception {
        var h = new Harness();
        byte[] unknownBlob = "not-an-identity".getBytes();
        h.channel.onData(agentRequest(
                new SshAgentMessage.SignRequest(unknownBlob, "data".getBytes(), 0)));

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(1);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.Failure.class);
    }

    @Test
    void fragmentedFramesAreReassembled() throws Exception {
        var h = new Harness();
        h.agent.addIdentity(SshKeyPair.generate(new Ed25519()), "frag");

        byte[] request = agentRequest(new SshAgentMessage.RequestIdentities());
        int split = 3; // inside the 4-byte length prefix itself
        h.channel.onData(new byte[]{request[0]});          // 1 byte: no message yet
        h.channel.onData(Arrays.copyOfRange(request, 1, split)); // still incomplete
        assertThat(h.agentResponses()).isEmpty();
        h.channel.onData(Arrays.copyOfRange(request, split, request.length)); // completes it

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(1);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.IdentitiesAnswer.class);
        assertThat(((SshAgentMessage.IdentitiesAnswer) responses[0]).identities()).hasSize(1);
    }

    @Test
    void twoMessagesInOneFrame() throws Exception {
        var h = new Harness();
        h.agent.addIdentity(SshKeyPair.generate(new Ed25519()), "multi");

        byte[] both = concat(
                agentRequest(new SshAgentMessage.RequestIdentities()),
                agentRequest(new SshAgentMessage.RemoveAllIdentities()));
        h.channel.onData(both);

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(2);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.IdentitiesAnswer.class);
        assertThat(responses[1]).isInstanceOf(SshAgentMessage.Success.class);
        assertThat(h.agent.size()).isZero(); // RemoveAllIdentities processed
    }

    @Test
    void malformedAgentMessageYieldsFailureResponse() throws Exception {
        var h = new Harness();
        // valid length prefix, unknown agent message type 0x63
        byte[] garbage = ByteBuffer.allocate(4 + 1).putInt(1).put((byte) 0x63).array();
        h.channel.onData(garbage);

        SshAgentMessage[] responses = h.agentResponses();
        assertThat(responses).hasSize(1);
        assertThat(responses[0]).isInstanceOf(SshAgentMessage.Failure.class);
    }

    @Test
    void channelMetadata() throws Exception {
        var h = new Harness();
        assertThat(h.channel.channelType()).isEqualTo("auth-agent@openssh.com");
        assertThat(h.channel.agent()).isSameAs(h.agent);
        assertThat(h.channel.localId()).isZero();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
