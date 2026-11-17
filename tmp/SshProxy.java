import java.io.*;
import java.net.*;

/**
 * Simple TCP proxy to capture SSH wire bytes.
 * Listens on one port and forwards to another.
 */
public class SshProxy {
    private static final int LISTEN_PORT = 2223;
    private static final int TARGET_PORT = 2222;

    public static void main(String[] args) throws IOException {
        System.out.println("Starting SSH proxy on port " + LISTEN_PORT + " -> localhost:" + TARGET_PORT);

        ServerSocket serverSocket = new ServerSocket(LISTEN_PORT);
        System.out.println("Proxy listening...");

        Socket clientSocket = serverSocket.accept();
        System.out.println("Client connected!");

        Socket targetSocket = new Socket("localhost", TARGET_PORT);
        System.out.println("Target connected!");

        // Start capture threads
        Thread clientToTarget = new Thread(() -> {
            try {
                copyAndCapture(clientSocket.getInputStream(), targetSocket.getOutputStream(), "C->T");
            } catch (IOException e) {
                System.err.println("C->T error: " + e.getMessage());
            }
        });

        Thread targetToClient = new Thread(() -> {
            try {
                copyAndCapture(targetSocket.getInputStream(), clientSocket.getOutputStream(), "T->C");
            } catch (IOException e) {
                System.err.println("T->C error: " + e.getMessage());
            }
        });

        clientToTarget.start();
        targetToClient.start();

        try {
            clientToTarget.join();
            targetToClient.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        System.out.println("Proxy finished!");
        serverSocket.close();
    }

    private static void copyAndCapture(InputStream in, OutputStream out, String direction) throws IOException {
        byte[] buffer = new byte[4096];
        int bytesRead;
        while ((bytesRead = in.read(buffer)) != -1) {
            // Parse and print SSH packet info
            parseAndPrintSshPacket(buffer, bytesRead, direction);

            // Forward
            out.write(buffer, 0, bytesRead);
            out.flush();
        }
        System.out.println(direction + " stream ended");
    }

    private static void parseAndPrintSshPacket(byte[] data, int length, String direction) {
        if (length < 4) return;

        int packetLength = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16) |
                          ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);

        if (packetLength + 4 > length) {
            // Incomplete packet, just print header
            System.out.printf("[%s] Packet header: len=%d (incomplete, need %d bytes)%n",
                direction, packetLength, packetLength + 4);
            return;
        }

        int padLength = data[4] & 0xFF;
        int msgType = data[5] & 0xFF;

        System.out.printf("[%s] Packet: len=%d, padLen=%d, msgType=%d (%s), payload=%d bytes%n",
            direction, packetLength, padLength, msgType, getMessageName(msgType), packetLength - 1 - padLength);

        // Print first 20 bytes of payload
        System.out.printf("[%s] First 20 payload bytes: %s%n",
            direction, bytesToHex(java.util.Arrays.copyOfRange(data, 5, Math.min(25, 5 + packetLength))));
    }

    private static String getMessageName(int type) {
        switch (type) {
            case 1: return "DISCONNECT";
            case 2: return "SSH_MSG_UNIMPLEMENTED";
            case 3: return "SSH_MSG_DEBUG";
            case 4: return "SSH_MSG_SERVICE_REQUEST";
            case 5: return "SSH_MSG_SERVICE_ACCEPT";
            case 20: return "SSH_MSG_KEXINIT";
            case 21: return "SSH_MSG_NEWKEYS";
            case 30: return "SSH_MSG_KEX_ECDH_INIT";
            case 31: return "SSH_MSG_KEX_ECDH_REPLY";
            case 6: return "SSH_MSG_USERAUTH_REQUEST";
            case 51: return "SSH_MSG_USERAUTH_SUCCESS";
            case 52: return "SSH_MSG_USERAUTH_FAILURE";
            case 90: return "SSH_MSG_GLOBAL_REQUEST";
            case 91: return "SSH_MSG_REQUEST_SUCCESS";
            case 92: return "SSH_MSG_REQUEST_FAILURE";
            case 94: return "SSH_MSG_CHANNEL_OPEN";
            case 95: return "SSH_MSG_CHANNEL_OPEN_CONFIRMATION";
            case 96: return "SSH_MSG_CHANNEL_OPEN_FAILURE";
            case 97: return "SSH_MSG_CHANNEL_WINDOW_ADJUST";
            case 98: return "SSH_MSG_CHANNEL_DATA";
            case 99: return "SSH_MSG_CHANNEL_CLOSE";
            case 100: return "SSH_MSG_CHANNEL_EOF";
            case 101: return "SSH_MSG_CHANNEL_OPEN_CONFIRMATION";
            case 102: return "SSH_MSG_CHANNEL_REQUEST";
            case 103: return "SSH_MSG_CHANNEL_SUCCESS";
            case 104: return "SSH_MSG_CHANNEL_FAILURE";
            default: return "UNKNOWN(" + type + ")";
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
}
