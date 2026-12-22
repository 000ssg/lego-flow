package ssg.legoflow.media.rtsp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ssg.legoflow.media.rtsp.protocol.RtspCodec;
import ssg.legoflow.media.rtsp.protocol.RtspRequest;
import ssg.legoflow.media.rtsp.protocol.RtspResponse;
import ssg.legoflow.media.rtsp.protocol.RtspStatus;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Socket-branch tests for {@link RtspConnection} against a loopback server
 * (real TCP — the path used against real RTSP servers in the interop tests).
 *
 * @since 0.3.0
 */
class RtspConnectionTest {

    private ServerSocket serverSocket;
    private int port;
    private Thread serverThread;

    @BeforeEach
    void startServer() throws Exception {
        serverSocket = new ServerSocket(0);
        port = serverSocket.getLocalPort();
    }

    @AfterEach
    void stopServer() throws Exception {
        if (serverThread != null) {
            serverThread.join(5000);
        }
        serverSocket.close();
    }

    /**
     * Starts a server thread that accepts one connection and answers each
     * request with the given fixed response bytes.
     */
    private void startFixedResponseServer(String response) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        serverThread = Thread.ofVirtual().start(() -> {
            try {
                try (Socket socket = serverSocket.accept()) {
                    OutputStream out = socket.getOutputStream();
                    byte[] body = response.getBytes(StandardCharsets.UTF_8);
                    // Answer every request on the connection with the fixed response
                    InputStream in = socket.getInputStream();
                    var codec = new RtspCodec();
                    byte[] buf = new byte[8192];
                    while (true) {
                        int n = in.read(buf);
                        if (n < 0) break;
                        RtspRequest request = codec.feedRequestData(java.nio.ByteBuffer.wrap(buf, 0, n));
                        if (request == null) continue;
                        out.write(body);
                        out.flush();
                    }
                }
            } catch (Exception e) {
                error.set(e);
            }
        });
    }

    private static String describeResponse(int cseq) {
        return "RTSP/1.0 200 OK\r\n"
                + "CSeq: " + cseq + "\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp().length() + "\r\n"
                + "\r\n" + sdp();
    }

    private static String sdp() {
        return "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=Test\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\n";
    }

    @Test
    void testConnectAndDescribe() throws Exception {
        startFixedResponseServer(describeResponse(1));
        var connection = new RtspConnection("127.0.0.1", port,
                Duration.ofSeconds(5), Duration.ofSeconds(5));
        RtspClient client = new RtspClient("rtsp://127.0.0.1:" + port + "/stream", connection);
        try {
            assertThat(connection.isOpen()).isTrue();
            RtspResponse response = client.describe();
            assertThat(response.status()).isEqualTo(RtspStatus.OK);
            assertThat(response.headers().cseq()).isEqualTo(1);
            assertThat(response.bodyAsString()).contains("v=0", "m=video");
        } finally {
            client.close();
        }
        assertThat(connection.isOpen()).isFalse();
    }

    @Test
    void testResponseSplitAcrossChunks() throws Exception {
        // Server writes the response in three fragments to exercise the
        // stream codec's TCP reassembly over the socket path.
        CountDownLatch connected = new CountDownLatch(1);
        serverThread = Thread.ofVirtual().start(() -> {
            try {
                try (Socket socket = serverSocket.accept()) {
                    connected.countDown();
                    InputStream in = socket.getInputStream();
                    byte[] buf = new byte[8192];
                    // Consume the request first
                    var codec = new RtspCodec();
                    RtspRequest request = null;
                    while (request == null) {
                        int n = in.read(buf);
                        if (n < 0) return;
                        request = codec.feedRequestData(java.nio.ByteBuffer.wrap(buf, 0, n));
                    }
                    OutputStream out = socket.getOutputStream();
                    String response = describeResponse(1);
                    byte[] full = response.getBytes(StandardCharsets.UTF_8);
                    out.write(full, 0, full.length / 3);
                    out.flush();
                    Thread.sleep(50);
                    out.write(full, full.length / 3, full.length / 3);
                    out.flush();
                    Thread.sleep(50);
                    out.write(full, 2 * full.length / 3, full.length - 2 * full.length / 3);
                    out.flush();
                }
            } catch (Exception ignored) {
            }
        });

        var connection = new RtspConnection("127.0.0.1", port,
                Duration.ofSeconds(5), Duration.ofSeconds(10));
        assertThat(connected.await(5, TimeUnit.SECONDS)).isTrue();
        RtspClient client = new RtspClient("rtsp://127.0.0.1:" + port + "/stream", connection);
        try {
            RtspResponse response = client.describe();
            assertThat(response.status()).isEqualTo(RtspStatus.OK);
            assertThat(response.bodyAsString()).isEqualTo(sdp());
        } finally {
            client.close();
        }
    }

    @Test
    void testSetupPlayTeardownFlow() throws Exception {
        // Full control plane over TCP: SETUP (Session+Transport), PLAY and
        // TEARDOWN with the Session header propagated by the client.
        serverThread = Thread.ofVirtual().start(() -> {
            try {
                try (Socket socket = serverSocket.accept()) {
                    OutputStream out = socket.getOutputStream();
                    InputStream in = socket.getInputStream();
                    var codec = new RtspCodec();
                    byte[] buf = new byte[8192];
                    while (true) {
                        int n = in.read(buf);
                        if (n < 0) break;
                        RtspRequest request = codec.feedRequestData(java.nio.ByteBuffer.wrap(buf, 0, n));
                        if (request == null) continue;
                        int cseq = request.headers().cseq();
                        String response = switch (request.method()) {
                            case SETUP -> "RTSP/1.0 200 OK\r\n"
                                    + "CSeq: " + cseq + "\r\n"
                                    + "Session: session-123;timeout=60\r\n"
                                    + "Transport: RTP/AVP;unicast;client_port=8000-8001;server_port=9000-9001\r\n"
                                    + "\r\n";
                            case PLAY, TEARDOWN -> "RTSP/1.0 200 OK\r\n"
                                    + "CSeq: " + cseq + "\r\n"
                                    + "Session: session-123\r\n"
                                    + "\r\n";
                            default -> "RTSP/1.0 405 Method Not Allowed\r\nCSeq: " + cseq + "\r\n\r\n";
                        };
                        out.write(response.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            }
        });

        var connection = new RtspConnection("127.0.0.1", port,
                Duration.ofSeconds(5), Duration.ofSeconds(5));
        RtspClient client = new RtspClient("rtsp://127.0.0.1:" + port + "/stream", connection);
        try {
            SetupResult setup = client.setup("RTP/AVP;unicast;client_port=8000-8001");
            assertThat(setup.sessionId()).isEqualTo("session-123");
            assertThat(setup.timeout()).isEqualTo(60);

            RtspResponse play = client.play();
            assertThat(play.status()).isEqualTo(RtspStatus.OK);
            assertThat(play.headers().cseq()).isEqualTo(2);

            RtspResponse teardown = client.teardown();
            assertThat(teardown.status()).isEqualTo(RtspStatus.OK);
            // the client keeps the session object; TEARDOWN only terminates it
            assertThat(client.session().orElseThrow().isActive()).isFalse();
        } finally {
            client.close();
        }
    }

    @Test
    void testReceiveAfterPeerCloseThrows() throws Exception {
        // Server accepts and immediately closes: a receive() must surface the
        // EOF as IOException, not hang or return null.
        CountDownLatch done = new CountDownLatch(1);
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket socket = serverSocket.accept()) {
                socket.close();
            } catch (Exception ignored) {
            } finally {
                done.countDown();
            }
        });
        var connection = new RtspConnection("127.0.0.1", port,
                Duration.ofSeconds(5), Duration.ofSeconds(5));
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(connection::receive).isInstanceOf(java.io.IOException.class);
        connection.close();
    }

    @Test
    void testClientThrowsOnExchangeFailure() throws Exception {
        // Server that closes the socket mid-exchange: the client's send()
        // must surface the failure (not swallow it).
        CountDownLatch done = new CountDownLatch(1);
        serverThread = Thread.ofVirtual().start(() -> {
            try (Socket socket = serverSocket.accept()) {
                socket.close();
            } catch (Exception ignored) {
            } finally {
                done.countDown();
            }
        });
        var connection = new RtspConnection("127.0.0.1", port,
                Duration.ofSeconds(5), Duration.ofSeconds(5));
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        RtspClient client = new RtspClient("rtsp://127.0.0.1:" + port + "/stream", connection);
        assertThatThrownBy(client::describe)
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("RTSP exchange failed");
        client.close();
    }
}
