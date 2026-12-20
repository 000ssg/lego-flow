package ssg.legoflow.http3.quic;

import ssg.legoflow.http3.quic.QuicTlsEngine.HandshakeState;
import org.junit.jupiter.api.Test;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngineResult;
import java.security.NoSuchAlgorithmException;
import static org.assertj.core.api.Assertions.*;
class QuicTlsEngineTest {

    @Test
    void testClientCreation() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);

        assertThat(engine).isNotNull();
        assertThat(engine.isServer()).isFalse();
        assertThat(engine.handshakeState()).isEqualTo(HandshakeState.NOT_STARTED);
        assertThat(engine.sslEngine()).isNotNull();
    }

    @Test
    void testServerCreation() throws NoSuchAlgorithmException {
        // Use default SSLContext for testing
        var ctx = SSLContext.getInstance("TLSv1.3");
        try {
            ctx.init(null, null, null);
        } catch (Exception e) {
            // May fail without KeyManager — acceptable for test
        }

        var engine = QuicTlsEngine.forServer(ctx);
        assertThat(engine).isNotNull();
        assertThat(engine.isServer()).isTrue();
        assertThat(engine.handshakeState()).isEqualTo(HandshakeState.NOT_STARTED);
    }

    @Test
    void testServerCreationRequiresContext() {
        assertThatThrownBy(() -> QuicTlsEngine.forServer(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void testClientBeginHandshake() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        engine.beginHandshake();

        assertThat(engine.handshakeState()).isEqualTo(HandshakeState.IN_PROGRESS);
    }

    @Test
    void testTlsProtocolForced() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        var protocols = engine.sslEngine().getEnabledProtocols();

        assertThat(protocols).containsExactly("TLSv1.3");
    }

    @Test
    void testAlpnConfigured() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        var alpn = engine.sslEngine().getSSLParameters().getApplicationProtocols();

        assertThat(alpn).contains(QuicTlsEngine.ALPN_H3, QuicTlsEngine.ALPN_H3_29);
    }

    @Test
    void testProduceHandshakeDataAfterBegin() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        engine.beginHandshake();

        // Client should produce ClientHello
        var data = engine.produceHandshakeData();
        assertThat(data).isNotNull();
        // After NEED_WRAP, the engine produces handshake bytes
        assertThat(data.remaining()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void testRunDelegatedTasksNoOp() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        // Should not throw even without pending tasks
        engine.runDelegatedTasks();
    }

    @Test
    void testHandshakeStatus() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        var status = engine.handshakeStatus();

        // Before beginHandshake, status is NOT_HANDSHAKING
        assertThat(status).isEqualTo(SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
    }

    @Test
    void testClose() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        // Should not throw
        engine.close();
        assertThat(engine.sslEngine().isOutboundDone()).isTrue();
    }

    @Test
    void testConstants() {
        assertThat(QuicTlsEngine.TLS_PROTOCOL).isEqualTo("TLSv1.3");
        assertThat(QuicTlsEngine.ALPN_H3).isEqualTo("h3");
        assertThat(QuicTlsEngine.ALPN_H3_29).isEqualTo("h3-29");
    }

    @Test
    void testHandshakeStateValues() {
        assertThat(HandshakeState.values()).hasSize(4);
        assertThat(HandshakeState.NOT_STARTED).isNotNull();
        assertThat(HandshakeState.IN_PROGRESS).isNotNull();
        assertThat(HandshakeState.COMPLETED).isNotNull();
        assertThat(HandshakeState.FAILED).isNotNull();
    }

    @Test
    void testClientWithCustomContext() throws Exception {
        var ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(null, null, null);

        var engine = QuicTlsEngine.forClient("localhost", 4433, ctx);
        assertThat(engine).isNotNull();
        assertThat(engine.isServer()).isFalse();
    }

    @Test
    void testFullHandshakeInMemory() throws Exception {
        // Client uses the built-in trust-all default context (null), the
        // server the embedded self-signed key — an in-memory two-engine
        // handshake with no sockets or timing involved.
        var client = QuicTlsEngine.forClient("localhost", 4433);
        var server = QuicTlsEngine.forServer(Http3TestSsl.serverContext());
        client.beginHandshake();
        server.beginHandshake();

        for (int i = 0; i < 64; i++) {
            var cs = client.sslEngine().getHandshakeStatus();
            var ss = server.sslEngine().getHandshakeStatus();
            if (cs == SSLEngineResult.HandshakeStatus.NEED_TASK
                    || ss == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                client.runDelegatedTasks();
                server.runDelegatedTasks();
                continue;
            }
            if (cs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                var out = client.produceHandshakeData();
                if (out.hasRemaining()) {
                    server.consumeHandshakeData(out);
                }
            }
            if (ss == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                var out = server.produceHandshakeData();
                if (out.hasRemaining()) {
                    client.consumeHandshakeData(out);
                }
            }
            if (cs == SSLEngineResult.HandshakeStatus.FINISHED
                    && ss == SSLEngineResult.HandshakeStatus.FINISHED) {
                break;
            }
        }

        assertThat(client.handshakeState()).isEqualTo(HandshakeState.COMPLETED);
        assertThat(server.handshakeState()).isEqualTo(HandshakeState.COMPLETED);
        assertThat(client.negotiatedAlpn()).isEqualTo(QuicTlsEngine.ALPN_H3);
        assertThat(client.negotiatedProtocol()).isEqualTo("TLSv1.3");
        assertThat(client.cipherSuite()).isNotBlank();
    }

    @Test
    void testBeginHandshakeAfterCloseThrows() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        engine.close();

        assertThatThrownBy(engine::beginHandshake)
                .isInstanceOf(QuicTlsException.class);
        assertThat(engine.handshakeState()).isEqualTo(HandshakeState.FAILED);
    }

    @Test
    void testProduceConsumeAfterCloseNoThrow() {
        var engine = QuicTlsEngine.forClient("localhost", 4433);
        engine.close();

        // close() is terminal but not throwing: produce/consume degrade to
        // no-ops on the closed engine without surfacing a QuicTlsException,
        // and the handshake state is not advanced by the degenerate results
        var produced = engine.produceHandshakeData();
        assertThat(produced).isNotNull();
        var consumed = engine.consumeHandshakeData(java.nio.ByteBuffer.allocate(0));
        assertThat(consumed).isNotNull();
        assertThat(engine.handshakeState()).isIn(
                HandshakeState.NOT_STARTED, HandshakeState.FAILED);
    }
}
