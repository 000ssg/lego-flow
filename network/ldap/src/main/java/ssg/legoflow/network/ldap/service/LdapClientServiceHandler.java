package ssg.legoflow.network.ldap.service;

import ssg.legoflow.network.ldap.transport.PipelineLdapTransport;
import ssg.legoflow.service.channel.ChannelHandler;
import ssg.legoflow.service.channel.DataChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Pipeline handler for the LDAP client service's channel (enforce_dpdf
 * Phase 5): the channel manager drives the channel, this handler feeds
 * the {@link PipelineLdapTransport} — and latches the async connect so
 * {@code doConnect} can fail fast on a refused/unreachable server.
 *
 * <p>The service's pipeline carries exactly this one channel (LDAP is
 * single-channel: every operation is a request/response on the same
 * connection), so no channel-identity guard is needed — the D-19
 * discipline applies once a protocol adds auxiliary channels.
 *
 * @since 0.3.0
 */
public final class LdapClientServiceHandler implements ChannelHandler {

    private static final Logger LOG = LoggerFactory.getLogger(LdapClientServiceHandler.class);

    private final LdapClientService ldapClientService;
    private volatile CountDownLatch connectLatch;
    private volatile Throwable connectError;

    public LdapClientServiceHandler(LdapClientService ldapClientService) {
        this.ldapClientService = ldapClientService;
    }

    void setConnectLatch(CountDownLatch latch) { this.connectLatch = latch; }

    /** The connect failure, if the async connect failed (consumed once). */
    Throwable takeConnectError() {
        var e = connectError;
        connectError = null;
        return e;
    }

    @Override
    public void onConnect(DataChannel channel) {
        var latch = connectLatch;
        if (latch != null) latch.countDown();
    }

    @Override
    public void onRead(DataChannel channel, ByteBuffer data) {
        var transport = ldapClientService.getTransport();
        if (transport != null && data != null && data.hasRemaining()) {
            transport.onRead(channel, data);
        }
    }

    @Override
    public void onWrite(DataChannel channel) {
        var transport = ldapClientService.getTransport();
        if (transport != null) {
            transport.onWrite(channel);
        }
    }

    @Override
    public void onDisconnect(DataChannel channel) {
        var transport = ldapClientService.getTransport();
        if (transport != null) {
            // Peer closed: latch EOF so a reader parked in
            // receiveWithTimeout (LdapClient receiving a reply) returns
            // -1 instead of burning its full read timeout.
            transport.markEof();
        }
        LOG.debug("LDAP client connection closed");
    }

    @Override
    public void onError(DataChannel channel, Throwable cause) {
        LOG.debug("LDAP client channel error", cause);
        var latch = connectLatch;
        if (latch != null) {
            connectError = cause;
            latch.countDown();
        }
        var ctx = ldapClientService.getServiceContext();
        if (ctx != null) ctx.setAttribute("ldap.client.error", cause);
    }

    public LdapClientService getLdapClientService() { return ldapClientService; }
}
