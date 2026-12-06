package ssg.legoflow.ftp.transport;

import ssg.legoflow.service.channel.DataChannel;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.TcpDataChannel;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * Pipeline transport for the FTP protocol — the service-branch control
 * channel (enforce_dpdf Phase 4): the manager-driven {@code DataChannel}'s
 * stream view feeds the FTP protocol core.
 *
 * @since 0.3.0
 */
public final class PipelineFtpTransport extends PipelineByteTransport implements FtpTransport {

    public PipelineFtpTransport(DataChannel channel) {
        super(channel);
    }

    private static InetAddress address(SocketAddress sa) {
        if (sa instanceof InetSocketAddress isa) {
            return isa.getAddress();
        }
        return InetAddress.getLoopbackAddress();
    }

    @Override
    public InetAddress localAddress() {
        if (!(getChannel() instanceof TcpDataChannel tcp)) {
            throw new UnsupportedOperationException("PipelineFtpTransport needs a TcpDataChannel");
        }
        try {
            return address(tcp.getSocketChannel().getLocalAddress());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("PipelineFtpTransport channel closed", e);
        }
    }

    @Override
    public InetAddress remoteAddress() {
        if (!(getChannel() instanceof TcpDataChannel tcp)) {
            throw new UnsupportedOperationException("PipelineFtpTransport needs a TcpDataChannel");
        }
        try {
            return address(tcp.getSocketChannel().getRemoteAddress());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("PipelineFtpTransport channel closed", e);
        }
    }
}