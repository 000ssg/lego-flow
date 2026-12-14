package ssg.legoflow.ssh.server;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Factory for executing commands on behalf of SSH clients.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface CommandFactory {

    /**
     * Executes a command.
     *
     * @param command the command string
     * @param out     the output stream
     * @param err     the error stream
     * @return the exit status code
     */
    int executeCommand(String command, OutputStream out, OutputStream err);

    /**
     * Executes a command with the client's channel data connected to the
     * command's standard input. The implementation must consume {@code in}
     * until the client sends CHANNEL_EOF (the server then closes it), which
     * is how stdin-bound commands (e.g. {@code cat}) terminate.
     *
     * <p>The default delegates to {@link #executeCommand(String, OutputStream,
     * OutputStream)}, discarding the client's input.
     *
     * @param in      client stdin (closed by the server on channel EOF)
     * @param command the command string
     * @param out     the output stream
     * @param err     the error stream
     * @return the exit status code
     */
    default int executeCommand(InputStream in, String command, OutputStream out, OutputStream err) {
        try {
            in.close();
        } catch (java.io.IOException ignored) {
            // stdin ignored — nothing to drain
        }
        return executeCommand(command, out, err);
    }

    /**
     * Executes a command on behalf of the authenticated user. Deployments that
     * map SSH users to OS accounts (OpenSSH-style setuid sshd) implement this;
     * the default ignores the user and runs as the server process user.
     *
     * @param user      the authenticated SSH user
     * @param in        client stdin (closed by the server on channel EOF)
     * @param command   the command string
     * @param out       the output stream
     * @param err       the error stream
     * @return the exit status code
     */
    default int executeCommand(String user, InputStream in, String command, OutputStream out, OutputStream err) {
        return executeCommand(in, command, out, err);
    }
}
