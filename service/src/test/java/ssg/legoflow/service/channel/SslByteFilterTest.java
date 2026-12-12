package ssg.legoflow.service.channel;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import javax.net.ssl.SSLContext;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

/**
 * L1 tests for the TLS byte filter (enforce_dpdf R-4): an in-memory
 * client/server handshake between two {@link SslByteFilter}s — the same
 * state machine the pipeline runs over the wire, minus the socket.
 */
class SslByteFilterTest {

    private static SSLContext clientCtx;
    private static SSLContext serverCtx;

    @BeforeAll
    static void buildContexts() {
        // Two contexts so each side gets its own engine (the permissive
        // trust manager makes the self-signed peer acceptable).
        clientCtx = TestSsl.context();
        serverCtx = TestSsl.context();
    }

    /** A one-direction pipe of queued buffers. */
    private record Pipe(List<ByteBuffer> queued) {
        Pipe() { this(new ArrayList<>()); }
        void enqueue(ByteBuffer b) { if (b.hasRemaining()) queued.add(b); }
        List<ByteBuffer> drain() {
            var out = List.copyOf(queued);
            queued.clear();
            return out;
        }
    }

    /** Feeds queued ciphertext into the filter; its output goes to out. */
    private static void drain(Pipe in, SslByteFilter filter, Pipe out) {
        for (var cipher : in.drain()) {
            for (var plain : filter.decrypt(cipher)) {
                out.enqueue(plain);
            }
        }
        for (var wrap : filter.drainWrap()) {
            out.enqueue(wrap);
        }
    }

    /** Pumps the handshake until both sides complete (bounded). */
    private static int pumpHandshake(SslByteFilter client, SslByteFilter server,
            Pipe clientToServer, Pipe serverToClient) {
        for (var wrap : client.drainWrap()) {
            clientToServer.enqueue(wrap); // client hello
        }
        int rounds = 0;
        while (!client.handshakeComplete() || !server.handshakeComplete()) {
            assertThat(rounds).as("handshake pump bounded").isLessThan(100);
            rounds++;
            drain(clientToServer, server, serverToClient);
            drain(serverToClient, client, clientToServer);
        }
        return rounds;
    }

    @Test
    void testHandshakeCompletesInMemory() {
        var client = new SslByteFilter(clientCtx.createSSLEngine("localhost", 443), true);
        var server = new SslByteFilter(serverCtx.createSSLEngine(), false);
        var cToS = new Pipe();
        var sToC = new Pipe();
        int rounds = pumpHandshake(client, server, cToS, sToC);
        assertThat(rounds).isGreaterThanOrEqualTo(2);
        assertThat(client.handshakeComplete()).isTrue();
        assertThat(server.handshakeComplete()).isTrue();
        assertThat(client.failure()).isNull();
        assertThat(server.failure()).isNull();
    }

    @Test
    void testApplicationDataBothDirections() {
        var client = new SslByteFilter(clientCtx.createSSLEngine("localhost", 443), true);
        var server = new SslByteFilter(serverCtx.createSSLEngine(), false);
        var cToS = new Pipe();
        var sToC = new Pipe();
        pumpHandshake(client, server, cToS, sToC);

        // Client → server
        var cText = "hello over tls";
        for (var buf : client.encrypt(ByteBuffer.wrap(cText.getBytes(StandardCharsets.UTF_8)))) {
            cToS.enqueue(buf);
        }
        drain(cToS, server, sToC);
        assertThat(new String(collect(sToC), StandardCharsets.UTF_8)).isEqualTo(cText);

        // Server → client
        var sText = "world back to you";
        for (var buf : server.encrypt(ByteBuffer.wrap(sText.getBytes(StandardCharsets.UTF_8)))) {
            sToC.enqueue(buf);
        }
        drain(sToC, client, cToS);
        assertThat(new String(collect(cToS), StandardCharsets.UTF_8)).isEqualTo(sText);
    }

    /** Growable byte sink (no checked exceptions). */
    private static final class Sink {
        private byte[] buf = new byte[64];
        private int len;

        void put(ByteBuffer b) {
            var d = b.duplicate();
            var n = d.remaining();
            if (len + n > buf.length) {
                buf = java.util.Arrays.copyOf(buf, Math.max(buf.length, len + n));
            }
            d.get(buf, len, n);
            len += n;
        }

        String asString() {
            return new String(buf, 0, len, StandardCharsets.UTF_8);
        }

        byte[] bytes() {
            return java.util.Arrays.copyOf(buf, len);
        }
    }

    /** Collects a pipe's queued bytes (in order) into one array. */
    private static byte[] collect(Pipe pipe) {
        var sink = new Sink();
        for (var buf : pipe.drain()) {
            sink.put(buf);
        }
        return sink.bytes();
    }

    @Test
    void testSplitCiphertextAcrossDecryptCalls() {
        var client = new SslByteFilter(clientCtx.createSSLEngine("localhost", 443), true);
        var server = new SslByteFilter(serverCtx.createSSLEngine(), false);
        var cToS = new Pipe();
        var sToC = new Pipe();
        pumpHandshake(client, server, cToS, sToC);

        var cText = "split across many reads";
        var cCipher = client.encrypt(ByteBuffer.wrap(cText.getBytes(StandardCharsets.UTF_8)));
        var all = new Sink();
        for (var buf : cCipher) {
            all.put(buf);
        }
        var wire = all.bytes();

        // Feed the server ONE BYTE at a time — records accumulate internally.
        var received = new Sink();
        for (var b : wire) {
            for (var plain : server.decrypt(ByteBuffer.wrap(new byte[]{b}))) {
                received.put(plain);
            }
        }
        assertThat(received.asString()).isEqualTo(cText);
    }

    @Test
    void testCorruptedHandshakeSurfacesFailure() {
        var client = new SslByteFilter(clientCtx.createSSLEngine("localhost", 443), true);
        var server = new SslByteFilter(serverCtx.createSSLEngine(), false);
        var cToS = new Pipe();
        var sToC = new Pipe();
        // Feed the client hello, then corrupt the server's first handshake
        // output before it reaches the client.
        cToS.enqueue(client.drainWrap().get(0));
        drain(cToS, server, sToC);
        var corrupted = sToC.drain().get(0);
        var bytes = corrupted.duplicate();
        var arr = new byte[bytes.remaining()];
        bytes.get(arr);
        // Flip the record TYPE byte: a bogus record kind is unambiguously
        // fatal. A mid-message flip is NOT reliably so — the TLS 1.3
        // ServerHello carries random bytes the client ignores, so the
        // handshake would plausibly survive a mid-byte tamper.
        arr[0] ^= 0xFF;
        var sToClientCorrupt = new Pipe();
        sToClientCorrupt.enqueue(ByteBuffer.wrap(arr));
        assertThatThrownBy(() -> drain(sToClientCorrupt, client, cToS))
                .isInstanceOf(Exception.class);
        assertThat(client.failure()).isNotNull();
        assertThat(client.handshakeComplete()).isFalse();
    }

    @Test
    void testFailureIsLatchedAndSticky() {
        var client = new SslByteFilter(clientCtx.createSSLEngine("localhost", 443), true);
        var server = new SslByteFilter(serverCtx.createSSLEngine(), false);
        var cToS = new Pipe();
        var sToC = new Pipe();
        cToS.enqueue(client.drainWrap().get(0));
        drain(cToS, server, sToC);
        var buf = sToC.drain().get(0);
        var bytes = buf.duplicate();
        var arr = new byte[bytes.remaining()];
        bytes.get(arr);
        arr[0] ^= 0xFF;
        var corrupt = new Pipe();
        corrupt.enqueue(ByteBuffer.wrap(arr));
        try {
            drain(corrupt, client, cToS);
        } catch (Exception ignored) {
            // expected — the corrupted record fails the handshake
        }
        var failure = client.failure();
        assertThat(failure).isNotNull();
        // decrypt and encrypt both refuse from here on
        assertThatThrownBy(() -> client.decrypt(ByteBuffer.wrap(new byte[]{1})))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.encrypt(ByteBuffer.wrap(new byte[]{1})))
                .isInstanceOf(IllegalStateException.class);
        assertThat(client.failure()).isSameAs(failure);
    }
}
