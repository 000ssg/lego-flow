package ssg.legoflow.ftp.server;

import ssg.legoflow.ftp.protocol.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.util.function.BooleanSupplier;

/**
 * The FTP control-channel command loop (enforce_dpdf Phase 4 — the
 * transport-agnostic server core).
 *
 * <p>Sends the greeting, then reads command lines, dispatches them
 * through the {@link FtpCommandHandler}, and runs data transfers for the
 * 150/125 "data connection opening" replies. It owns no sockets: the
 * branch supplies the control channel's streams (the socket branch feeds
 * socket streams, the service branch feeds the
 * {@code PipelineFtpTransport}'s stream view) and the
 * {@link DataConnectionSource} for the per-transfer data channels —
 * only the byte source/sink differs (the same split the client core has).
 *
 * <p>The loop blocks on {@code readLine}; the socket branch runs it on a
 * virtual thread per client, the service branch on a processing thread
 * per accepted control channel.
 *
 * @since 0.3.0
 */
public final class FtpControlLoop {

    private static final Logger LOG = LoggerFactory.getLogger(FtpControlLoop.class);

    private final FtpSession session;
    private final FtpCommandHandler handler;
    private final FtpServerConfig config;
    private final BufferedReader in;
    private final OutputStream out;
    private final InetAddress controlLocalAddress;
    private final BooleanSupplier running;

    public FtpControlLoop(FtpSession session, FtpCommandHandler handler, FtpServerConfig config,
                          BufferedReader in, OutputStream out,
                          InetAddress controlLocalAddress, BooleanSupplier running) {
        this.session = session;
        this.handler = handler;
        this.config = config;
        this.in = in;
        this.out = out;
        this.controlLocalAddress = controlLocalAddress;
        this.running = running;
    }

    /**
     * Runs the control loop until the client disconnects, sends QUIT, or
     * the server stops.
     *
     * @throws IOException if a control-channel I/O error occurs
     */
    public void run() throws IOException {
        // Send greeting
        FtpReply greeting = FtpReply.of(FtpReplyCode.SERVICE_READY, config.serverName() + " ready");
        FtpProtocolCodec.writeReply(out, greeting);

        // Command loop
        String line;
        while (running.getAsBoolean() && (line = in.readLine()) != null) {
            if (line.isBlank()) continue;

            String[] parsed = FtpProtocolCodec.decodeCommand(line);
            String cmdStr = parsed[0];
            String argument = parsed[1];

            FtpCommand command;
            try {
                command = FtpCommand.parse(cmdStr);
            } catch (IllegalArgumentException e) {
                FtpProtocolCodec.writeReply(out,
                        FtpReply.of(FtpReplyCode.SYNTAX_ERROR, "Unknown command: " + cmdStr));
                continue;
            }

            FtpReply reply = handler.handle(command, argument, controlLocalAddress);
            FtpProtocolCodec.writeReply(out, reply);

            // Handle data transfer commands
            if (reply.code() == 150 || reply.code() == 125) {
                handleDataCommand(command, argument);
            }

            if (command == FtpCommand.QUIT) {
                break;
            }
        }
    }

    private void handleDataCommand(FtpCommand command, String argument) {
        try {
            switch (command) {
                case LIST -> {
                    String listData = handler.generateListOutput(argument);
                    handler.performDataTransfer(listData);
                }
                case NLST -> {
                    String nlstData = handler.generateNlstOutput(argument);
                    handler.performDataTransfer(nlstData);
                }
                case MLSD -> {
                    String mlsdData = handler.generateMlsdOutput(argument);
                    handler.performDataTransfer(mlsdData);
                }
                case RETR -> handler.performRetrieve(argument);
                case STOR -> handler.performStore(argument, false);
                case STOU -> handler.performStore(java.util.UUID.randomUUID().toString(), false);
                case APPE -> handler.performStore(argument, true);
                default -> { /* no data transfer */ }
            }
            FtpProtocolCodec.writeReply(out,
                    FtpReply.of(FtpReplyCode.CLOSING_DATA_CONNECTION, "Transfer complete"));
        } catch (IOException e) {
            LOG.error("Data transfer error for {}: {}", command, e.getMessage());
            try {
                FtpProtocolCodec.writeReply(out,
                        FtpReply.of(FtpReplyCode.CONNECTION_CLOSED_TRANSFER_ABORTED, e.getMessage()));
            } catch (IOException ignored) {}
        }
    }
}
