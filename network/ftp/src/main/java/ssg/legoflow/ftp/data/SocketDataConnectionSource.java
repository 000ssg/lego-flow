package ssg.legoflow.ftp.data;

import java.io.IOException;
import java.net.InetAddress;

/**
 * Socket-branch {@link DataConnectionSource} (enforce_dpdf Phase 4):
 * delegates to the raw-socket data connections via {@link DataConnectionFactory}.
 *
 * @since 0.3.0
 */
public final class SocketDataConnectionSource implements DataConnectionSource {

    @Override
    public DataConnection passiveClient(InetAddress serverAddress, int port) {
        return DataConnectionFactory.createPassiveClient(serverAddress, port);
    }

    @Override
    public DataConnection activeClient(InetAddress localAddress) throws IOException {
        return DataConnectionFactory.createActiveClient(localAddress, 0);
    }

    @Override
    public DataConnection passiveServer(InetAddress localAddress, int port) throws IOException {
        return DataConnectionFactory.createPassiveServer(localAddress, port);
    }

    @Override
    public DataConnection activeServer(InetAddress clientAddress, int port) {
        return DataConnectionFactory.createActiveServer(clientAddress, port);
    }
}
