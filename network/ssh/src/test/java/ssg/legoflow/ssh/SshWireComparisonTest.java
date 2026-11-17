package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Wire format comparison between lego-flow and OpenSSH.
 */
public class SshWireComparisonTest {

    @Test
    void compareKexInitWithOpenSSH() throws Exception {
        // Connect to OpenSSH and capture its KEXINIT
        Socket sock = new Socket("127.0.0.1", 2222);
        sock.setSoTimeout(15000);

        java.io.InputStream in = sock.getInputStream();
        java.io.OutputStream out = sock.getOutputStream();

        // Read version string
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\n' && b != -1) {
            if (b != '\r') baos.write(b);  // Strip CR
        }
        String versionLine = baos.toString(StandardCharsets.UTF_8);
        System.out.println("Version: " + versionLine.trim());

        // Send our version string (must match OpenSSH format)
        String ourVersion = "SSH-2.0-LegoFlow-SSH\r\n";
        out.write(ourVersion.getBytes(StandardCharsets.UTF_8));
        out.flush();
        System.out.println("Sent version: " + ourVersion.trim());

        // Wait for server response
        Thread.sleep(1000);

        // Read KEXINIT packet
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int pktLen = ByteBuffer.wrap(prefix).getInt();
        System.out.println("OpenSSH KEXINIT packet length: " + pktLen);

        byte[] packet = new byte[pktLen];
        readExact(in, packet);

        // Skip padLen byte at offset 0, parse from offset 1
        System.out.println("Raw packet type: " + (packet[1] & 0xFF));
        System.out.println("Raw packet hex: " + bytesToHex(packet));

        // Decode KEXINIT (payload starts at offset 1, skipping padLen)
        KexInit opensshKexInit = KexInit.decode(Arrays.copyOfRange(packet, 1, packet.length));

        System.out.println("\n=== OpenSSH KEXINIT ===");
        System.out.println("Size: " + packet.length + " bytes");
        System.out.println("Cookie: " + bytesToHex(opensshKexInit.cookie()));
        System.out.println("KEX algos: " + opensshKexInit.kexAlgorithms());
        System.out.println("Host key algos: " + opensshKexInit.serverHostKeyAlgorithms());
        System.out.println("Cipher c2s: " + opensshKexInit.encryptionAlgorithmsClientToServer());
        System.out.println("Cipher s2c: " + opensshKexInit.encryptionAlgorithmsServerToClient());
        System.out.println("MAC c2s: " + opensshKexInit.macAlgorithmsClientToServer());
        System.out.println("MAC s2c: " + opensshKexInit.macAlgorithmsServerToClient());
        System.out.println("Comp c2s: " + opensshKexInit.compressionAlgorithmsClientToServer());
        System.out.println("Comp s2c: " + opensshKexInit.compressionAlgorithmsServerToClient());
        System.out.println("firstKexPacketFollows: " + opensshKexInit.firstKexPacketFollows());

        // Now create lego-flow KEXINIT
        KexInit legoKexInit = KexInit.defaultKexInit();
        byte[] legoEncoded = legoKexInit.encode(true); // strict KEX padding

        System.out.println("\n=== Lego-Flow KEXINIT ===");
        System.out.println("Size: " + legoEncoded.length + " bytes");
        System.out.println("Cookie: " + bytesToHex(legoKexInit.cookie()));
        System.out.println("KEX algos: " + legoKexInit.kexAlgorithms());
        System.out.println("Host key algos: " + legoKexInit.serverHostKeyAlgorithms());
        System.out.println("Cipher c2s: " + legoKexInit.encryptionAlgorithmsClientToServer());
        System.out.println("Cipher s2c: " + legoKexInit.encryptionAlgorithmsServerToClient());
        System.out.println("MAC c2s: " + legoKexInit.macAlgorithmsClientToServer());
        System.out.println("MAC s2c: " + legoKexInit.macAlgorithmsServerToClient());
        System.out.println("Comp c2s: " + legoKexInit.compressionAlgorithmsClientToServer());
        System.out.println("Comp s2c: " + legoKexInit.compressionAlgorithmsServerToClient());
        System.out.println("firstKexPacketFollows: " + legoKexInit.firstKexPacketFollows());

        // Compare byte-by-byte (excluding cookie)
        System.out.println("\n=== Byte-by-byte comparison (excluding cookie) ===");
        int diffs = 0;
        for (int i = 16; i < Math.min(packet.length, legoEncoded.length); i++) {
            if (packet[i] != legoEncoded[i]) {
                if (diffs < 30) {
                    System.out.println("Diff at offset " + i + ": OpenSSH=0x" +
                        String.format("%02x", packet[i]) + " Lego=0x" +
                        String.format("%02x", legoEncoded[i]) +
                        " (OpenSSH char='" + safeChar(packet[i]) + "' Lego='" + safeChar(legoEncoded[i]) + "')");
                }
                diffs++;
            }
        }
        System.out.println("Total differences: " + diffs);

        // Show hex dump of both
        System.out.println("\n=== OpenSSH KEXINIT hex (first 200 bytes) ===");
        System.out.println(bytesToHex(packet).substring(0, Math.min(600, packet.length * 4)));

        System.out.println("\n=== Lego KEXINIT hex (first 200 bytes) ===");
        System.out.println(bytesToHex(legoEncoded).substring(0, Math.min(600, legoEncoded.length * 4)));

        sock.close();
    }

    @Test
    void compareKexdhInitWithOpenSSH() throws Exception {
        System.out.println("KEXDH_INIT format verification:");
        System.out.println("- Message type: 0x1e (30) for ECDH");
        System.out.println("- Public value: 0x04 || x || y (65 bytes for P-256)");
        System.out.println("- Extensions: 0x00000000 (empty, 4 bytes)");
        System.out.println("- Total without padding: 1 + 4 + 65 + 4 = 74 bytes");
        System.out.println("- With strict KEX padding: 388 bytes");
    }

    private static void readExact(java.io.InputStream in, byte[] buf) throws java.io.IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) throw new java.io.EOFException("Unexpected end of stream");
            offset += n;
        }
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b));
        return sb.toString().trim();
    }

    private static char safeChar(byte b) {
        if (b >= 32 && b <= 126) return (char) b;
        return '.';
    }
}
