package ssg.legoflow.ftp.service;

import ssg.legoflow.ftp.data.DataConnection;
import ssg.legoflow.ftp.data.DataConnectionSource;
import ssg.legoflow.service.Service;
import ssg.legoflow.service.channel.PipelineByteTransport;
import ssg.legoflow.service.channel.ServerDataChannel;
import ssg.legoflow.service.channel.TcpDataChannel;
import ssg.legoflow.service.manager.SelectableChannelManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The service-branch {@link DataConnectionSource} (enforce_dpdf Phase
 * 4.6): every data connection is a manager-driven auxiliary
 * {@code DataChannel} on the owner service's pipeline, bridged by the
 * shared {@link FtpServiceDataHandler}.
 *
 * <ul>
 *   <li>{@link #passiveClient}/{@link #activeServer} — connectable
 *       auxiliary channels (the peer address comes from the PASV/EPSV
 *       reply or the PORT/EPRT argument).</li>
 *   <li>{@link #activeClient}/{@link #passiveServer} — auxiliary server
 *       channels; the listener binds in the constructor so
 *       {@link DataConnection#localPort()} is valid for the advertisement
 *       (PORT argument / PASV-EPSV reply) before the transfer opens.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class ServiceDataConnectionSource implements DataConnectionSource {

    private final Service<?, ?> owner;
    private final SelectableChannelManager manager;
    private final FtpServiceDataHandler handler;
    /** Open connections — closed on owner teardown. */
    private final Set<ServiceDataConnection> open = ConcurrentHashMap.newKeySet();

    public ServiceDataConnectionSource(Service<?, ?> owner, SelectableChannelManager manager,
                                       FtpServiceDataHandler handler) {
        this.owner = owner;
        this.manager = manager;
        this.handler = handler;
    }

    @Override
    public DataConnection passiveClient(InetAddress serverAddress, int port) throws IOException {
        return connectConn(new InetSocketAddress(serverAddress, port));
    }

    @Override
    public DataConnection activeServer(InetAddress clientAddress, int port) throws IOException {
        return connectConn(new InetSocketAddress(clientAddress, port));
    }

    private ServiceDataConnection connectConn(InetSocketAddress target) throws IOException {
        var socketChannel = SocketChannel.open();
        socketChannel.configureBlocking(false);
        var channel = new TcpDataChannel(socketChannel);
        var transport = new PipelineByteTransport(channel);
        var conn = new ServiceDataConnection(owner, manager, handler, channel, transport, target);
        conn.attachReleaseHook(() -> open.remove(conn));
        open.add(conn);
        return conn;
    }

    @Override
    public DataConnection activeClient(InetAddress localAddress) throws IOException {
        return listenerConn(localAddress, 0);
    }

    @Override
    public DataConnection passiveServer(InetAddress localAddress, int port) throws IOException {
        return listenerConn(localAddress, port);
    }

    private ServiceDataConnection listenerConn(InetAddress localAddress, int port) throws IOException {
        var ssc = ServerSocketChannel.open();
        try {
            ssc.bind(new InetSocketAddress(localAddress, port));
            ssc.configureBlocking(false);
        } catch (IOException e) {
            ssc.close();
            throw new IOException("Failed to bind FTP data listener: "
                    + localAddress + ":" + port, e);
        }
        var listener = new ServerDataChannel(ssc);
        int boundPort = ((InetSocketAddress) ssc.getLocalAddress()).getPort();
        var conn = new ServiceDataConnection(owner, manager, handler, listener, boundPort);
        conn.attachReleaseHook(() -> open.remove(conn));
        try {
            // Register before returning: the peer may connect as soon as
            // the advertisement (PASV/EPSV reply, PORT 200) goes out.
            manager.registerAuxiliaryServerChannel(owner, listener);
        } catch (RuntimeException e) {
            conn.close();
            if (e instanceof UncheckedIOException uioe) {
                throw new IOException("Failed to register FTP data listener", uioe.getCause());
            }
            throw new IOException("Failed to register FTP data listener", e);
        }
        open.add(conn);
        return conn;
    }

    /** Closes every open connection (owner teardown) and releases them. */
    public void closeAll() {
        for (var conn : open) {
            try {
                conn.close();
            } catch (Exception e) {
                // Teardown: one connection's failure must not pin the rest.
            }
        }
        open.clear();
    }

    /** The number of currently open data connections (for tests/teardown). */
    public int openCount() {
        return open.size();
    }
}
