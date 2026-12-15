package ssg.legoflow.benchmarks.service;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import ssg.legoflow.service.channel.SslByteFilter;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Phase-2 instrument for the TLS synchronization tax (PERFORMANCE_IMPROVEMENTS_2.md
 * P1-8): a real TLS session pair driven through the production
 * {@link SslByteFilter} versus the raw {@link SSLEngine}.
 *
 * <p>The decision gate from the document: proceed to the lock refinement
 * (hand-off ownership token) only if the filter's cost exceeds ~50 % of a
 * TLS round trip. The instruments:
 * <ul>
 * <li>{@code roundTrip} — one 1 KB application-data ping-pong (wrap+unwrap
 *     on both sides) through the filters, single thread: the per-call
 *     bookkeeping plus the (uncontended) lock; {@code roundTripDirect} is
 *     the same ping-pong on raw engines (the baseline);</li>
 * <li>{@code filterContended} — the production two-thread shape: TWO filter
 *     instances, each driven by an encrypting thread and a decrypting
 *     thread (the selector thread reads, the protocol thread writes — the
 *     documented constraint behind the blanket {@code synchronized}). A
 *     real round trip keeps both sessions valid; ops per thread = one
 *     1 KB round trip. If the monitor serializes the two drivers, the
 *     contended throughput collapses toward the single-thread round-trip
 *     rate — that gap is the synchronization tax.</li>
 * </ul>
 *
 * <p>The embedded key material is the same loopback-only self-signed pair
 * the service-module tests use (service test {@code TestSsl}); the
 * benchmarks module is excluded from publish. Never ship this key.
 */
public class SslFilterBenchmark {

    static final int APP_DATA = 1024;

    // ── Embedded loopback-only test key (see service TestSsl) ──
    private static final String KEY_PEM = """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg6zN6QD9QuG31mTnC
            1SnoODaSoTSmZ5LNn8QbIVDaGBihRANCAAQydOojT0yMP4XgECWX1aVBHjNrVq0g
            vzukX8EmBd1McRlFgmyrbhG+Z319bwPE8wcAxJauGBh5iKhoq+iNoIQt
            -----END PRIVATE KEY-----
            """;

    private static final String CERT_PEM = """
            -----BEGIN CERTIFICATE-----
            MIIBITCByAIJAPBzcZUnMmjhMAoGCCqGSM49BAMCMBkxFzAVBgNVBAMMDmxlZ28t
            Zmxvdy10ZXN0MB4XDTI2MTIwNjEwNTUwNloXDTM2MTIwMzEwNTUwNlowGTEXMBUG
            A1UEAwwObGVnby1mbG93LXRlc3QwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQy
            dOojT0yMP4XgECWX1aVBHjNrVq0gvzukX8EmBd1McRlFgmyrbhG+Z319bwPE8wcA
            xJauGBh5iKhoq+iNoIQtMAoGCCqGSM49BAMCA0gAMEUCIQCtE1egUHvNr5VT3p/g
            ndT2xeCd6CAPM3wD2Ej7djO0NgIgNYiBlbOqROJNl2A3idKzl7evGC6l/ChkA3Ux
            jrfce9o=
            -----END CERTIFICATE-----
            """;

    private static byte[] pemBody(String pem) {
        var lines = pem.lines()
                .map(String::trim)
                .filter(l -> !l.isEmpty() && !l.startsWith("-----"))
                .toList();
        return Base64.getMimeDecoder().decode(String.join("", lines));
    }

    private static KeyPair keyPair() {
        try {
            var kf = KeyFactory.getInstance("EC");
            var key = kf.generatePrivate(new PKCS8EncodedKeySpec(pemBody(KEY_PEM)));
            var cf = CertificateFactory.getInstance("X.509");
            var cert = (X509Certificate) cf.generateCertificate(
                    new ByteArrayInputStream(pemBody(CERT_PEM)));
            return new KeyPair(cert.getPublicKey(), key);
        } catch (Exception e) {
            throw new AssertionError("Failed to load test key pair", e);
        }
    }

    private static X509Certificate cert() {
        try {
            var cf = CertificateFactory.getInstance("X.509");
            return (X509Certificate) cf.generateCertificate(
                    new ByteArrayInputStream(pemBody(CERT_PEM)));
        } catch (Exception e) {
            throw new AssertionError("Failed to load test certificate", e);
        }
    }

    private static SSLContext sslContext() {
        try {
            var ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            var chain = new X509Certificate[]{cert()};
            ks.setKeyEntry("lego-flow-test", keyPair().getPrivate(), new char[0], chain);
            var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, new char[0]);
            var ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), new TrustManager[]{new TrustAll()}, null);
            return ctx;
        } catch (Exception e) {
            throw new AssertionError("Failed to build test SSLContext", e);
        }
    }

    /** Accepts any peer — the embedded cert is self-signed. */
    private static final class TrustAll extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) { }
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    /**
     * Completes the handshake between a client and a server filter:
     * the same fixed flight pump the production loop uses
     * (drainWrap → peer decrypt, until both report completion).
     */
    static void handshake(SslByteFilter client, SslByteFilter server) {
        var toServer = client.drainWrap(); // client hello
        int stuck = 0;
        while (!client.handshakeComplete() || !server.handshakeComplete()) {
            if (!toServer.isEmpty()) {
                for (var b : toServer) server.decrypt(b);
                toServer = List.of();
            }
            var toClient = server.drainWrap();
            if (!toClient.isEmpty()) {
                for (var b : toClient) client.decrypt(b);
                toClient = List.of();
            }
            toServer = client.drainWrap();
            if (toServer.isEmpty() && toClient.isEmpty()) {
                if (++stuck > 50) {
                    throw new AssertionError("TLS handshake stalled");
                }
            } else {
                stuck = 0;
            }
        }
    }

    @org.openjdk.jmh.annotations.State(Scope.Benchmark)
    public static class State {

        SslByteFilter clientFilter;
        SslByteFilter serverFilter;
        SSLEngine clientEngine;
        SSLEngine serverEngine;
        ByteBuffer plaintext = ByteBuffer.allocate(APP_DATA);
        /** Contended-bench per-thread buffers — the group threads must not share. */
        ByteBuffer plaintextA = ByteBuffer.allocate(APP_DATA);
        ByteBuffer plaintextB = ByteBuffer.allocate(APP_DATA);
        // Sized to the negotiated packet buffer in @Setup — the JDK's
        // SSLEngine.wrap returns BUFFER_OVERFLOW when dst.remaining() is below
        // getPacketBufferSize() (worst-case record), regardless of the actual
        // record size. SslByteFilter sizes its scratch the same way (lines
        // 109-110); the raw-engine baseline must use the same contract.
        ByteBuffer[] engineIn;
        ByteBuffer[] engineOut;

        private static void fill(ByteBuffer buf) {
            byte[] app = new byte[APP_DATA];
            for (int i = 0; i < APP_DATA; i++) app[i] = (byte) (i % 251);
            buf.put(app);
            buf.flip();
        }

        @Setup
        public void setup() {
            var ctx = sslContext();
            clientEngine = ctx.createSSLEngine();
            serverEngine = ctx.createSSLEngine();
            clientFilter = new SslByteFilter(clientEngine, true);
            serverFilter = new SslByteFilter(serverEngine, false);
            handshake(clientFilter, serverFilter);
            var io = Math.max(
                    clientEngine.getSession().getPacketBufferSize(),
                    clientEngine.getSession().getApplicationBufferSize());
            engineIn = new ByteBuffer[]{ByteBuffer.allocate(io)};
            engineOut = new ByteBuffer[]{ByteBuffer.allocate(io)};

            fill(plaintext);
            fill(plaintextA);
            fill(plaintextB);
        }

        @TearDown
        public void teardown() {
            // No peer close_notify was exchanged during the benchmark: closeInbound
            // throws for that — teardown hygiene only, never measurement.
            for (var e : new SSLEngine[]{clientEngine, serverEngine}) {
                try {
                    e.closeOutbound();
                } catch (Exception ignored) {
                }
                try {
                    e.closeInbound();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** One 1 KB application-data ping-pong through the production filters. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double roundTrip(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.plaintext.position(0);
        var toServer = s.clientFilter.encrypt(s.plaintext);
        if (toServer.isEmpty()) throw new AssertionError("encrypt produced nothing");
        for (var b : toServer) s.serverFilter.decrypt(b);
        s.plaintext.position(0);
        var toClient = s.serverFilter.encrypt(s.plaintext);
        if (toClient.isEmpty()) throw new AssertionError("encrypt produced nothing");
        for (var b : toClient) s.clientFilter.decrypt(b);
        bh.consume(toServer.size() + toClient.size());
        return 0.0;
    }

    /** The same ping-pong on raw engines (no filter, no lock bookkeeping). */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public double roundTripDirect(State s, org.openjdk.jmh.infra.Blackhole bh) throws Exception {
        s.plaintext.position(0);
        s.engineIn[0].clear();
        var r1 = s.clientEngine.wrap(s.plaintext, s.engineIn[0]);
        // Guard: the benchmark is meaningless if the engine did not actually
        // encrypt the payload (a 0/0 OK would quietly measure nothing).
        if (r1.bytesConsumed() < APP_DATA) {
            throw new AssertionError("wrap consumed only " + r1.bytesConsumed()
                    + " status=" + r1.getStatus()
                    + " handshake=" + s.clientEngine.getHandshakeStatus()
                    + " inPos=" + s.plaintext.position() + " inLim=" + s.plaintext.limit()
                    + " outRem=" + s.engineIn[0].remaining());
        }
        if (r1.getStatus() == SSLEngineResult.Status.OK) {
            s.engineIn[0].flip();
            s.engineOut[0].clear();
            var u1 = s.serverEngine.unwrap(s.engineIn[0], s.engineOut[0]);
            if (u1.getStatus() != SSLEngineResult.Status.OK) {
                throw new AssertionError("unwrap failed: " + u1.getStatus());
            }
        }
        s.plaintext.position(0);
        s.engineIn[0].clear();
        var r2 = s.serverEngine.wrap(s.plaintext, s.engineIn[0]);
        if (r2.bytesConsumed() < APP_DATA) {
            throw new AssertionError("wrap consumed only " + r2.bytesConsumed());
        }
        if (r2.getStatus() == SSLEngineResult.Status.OK) {
            s.engineIn[0].flip();
            s.engineOut[0].clear();
            var u2 = s.clientEngine.unwrap(s.engineIn[0], s.engineOut[0]);
            if (u2.getStatus() != SSLEngineResult.Status.OK) {
                throw new AssertionError("unwrap failed: " + u2.getStatus());
            }
        }
        bh.consume(r1.getStatus() == r2.getStatus());
        return 0.0;
    }

    /**
     * Contended: thread A encrypts on the client filter AND decrypts on the
     * server filter; thread B encrypts on the server filter AND decrypts on
     * the client filter — so BOTH instances are driven by an encrypting and
     * a decrypting thread, the exact production shape. A real round trip
     * keeps both sessions valid.
     */
    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("filterContended")
    public void threadA(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.plaintextA.position(0);
        var toServer = s.clientFilter.encrypt(s.plaintextA);
        if (toServer.isEmpty()) throw new AssertionError("encrypt produced nothing");
        for (var b : toServer) s.serverFilter.decrypt(b);
        bh.consume(toServer.size());
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @Group("filterContended")
    public void threadB(State s, org.openjdk.jmh.infra.Blackhole bh) {
        s.plaintextB.position(0);
        var toClient = s.serverFilter.encrypt(s.plaintextB);
        if (toClient.isEmpty()) throw new AssertionError("encrypt produced nothing");
        for (var b : toClient) s.clientFilter.decrypt(b);
        bh.consume(toClient.size());
    }
}
