package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Compare OpenSSH and lego-flow KEXINIT formats.
 */
public class SshKexInitCompareTest {

    @Test
    void compareKexInitFormats() throws Exception {
        // Capture OpenSSH server's KEXINIT
        System.out.println("=== OpenSSH Server KEXINIT ===");
        byte[] serverKexInit = captureServerKexInit();
        System.out.println("Length: " + serverKexInit.length);
        System.out.println("First 80 bytes: " + bytesToHex(Arrays.copyOf(serverKexInit, 80)));
        System.out.println("Last 40 bytes: " + bytesToHex(Arrays.copyOfRange(serverKexInit, serverKexInit.length - 40, serverKexInit.length)));
        // Skip 5-byte packet header before parsing KEXINIT
        parseKexInit(Arrays.copyOfRange(serverKexInit, 5, serverKexInit.length), "Server");

        // Capture our KEXINIT
        System.out.println("\n=== Our KEXINIT ===");
        KexInit ourKexInit = KexInit.defaultKexInit();
        byte[] ourKexInitBytes = ourKexInit.encode(true);
        System.out.println("Length: " + ourKexInitBytes.length);
        System.out.println("First 80 bytes: " + bytesToHex(Arrays.copyOf(ourKexInitBytes, 80)));
        System.out.println("Last 40 bytes: " + bytesToHex(Arrays.copyOfRange(ourKexInitBytes, ourKexInitBytes.length - 40, ourKexInitBytes.length)));
        parseKexInit(ourKexInitBytes, "Ours");

        // Compare
        System.out.println("\n=== Comparison ===");
        System.out.println("Length difference: " + (serverKexInit.length - ourKexInitBytes.length));

        // Find first difference
        int minLen = Math.min(serverKexInit.length, ourKexInitBytes.length);
        for (int i = 0; i < minLen; i++) {
            if (serverKexInit[i] != ourKexInitBytes[i]) {
                System.out.println("First difference at byte " + i);
                System.out.println("Server: " + bytesToHex(Arrays.copyOfRange(serverKexInit, Math.max(0, i-10), i+10)));
                System.out.println("Ours:   " + bytesToHex(Arrays.copyOfRange(ourKexInitBytes, Math.max(0, i-10), i+10)));
                break;
            }
        }
    }

    private byte[] captureServerKexInit() throws Exception {
        Socket sock = new Socket("127.0.0.1", 2222);
        sock.setSoTimeout(15000);
        OutputStream out = sock.getOutputStream();
        InputStream in = sock.getInputStream();

        // Send version
        out.write("SSH-2.0-OpenSSH_10.3\r\n".getBytes());
        out.flush();

        // Read version line
        ByteArrayOutputStream versionBaos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') continue;
            if (b == '\n') break;
            versionBaos.write(b);
        }
        System.out.println("Server version: " + versionBaos.toString("ASCII").trim());

        // Wait for KEXINIT
        Thread.sleep(200);

        // Read available data
        byte[] data = new byte[4096];
        int totalRead = 0;
        while (totalRead < data.length) {
            int toRead = Math.min(data.length - totalRead, Math.max(1, in.available()));
            int n = in.read(data, totalRead, toRead);
            if (n < 0) break;
            totalRead += n;
            if (totalRead >= 100) break;
        }

        sock.close();
        return Arrays.copyOf(data, totalRead);
    }

    private void parseKexInit(byte[] kexInit, String label) {
        int pos = 0;

        // Message type
        int msgType = kexInit[pos] & 0xFF;
        System.out.println(label + " MSG: " + msgType);
        pos++;

        // Cookie
        byte[] cookie = Arrays.copyOfRange(kexInit, pos, pos + 16);
        System.out.println(label + " Cookie: " + bytesToHex(cookie));
        pos += 16;

        // Algorithm lists
        String[] fields = {"KexAlgorithms", "HostKeyAlgorithms",
            "EncC2S", "EncS2C", "MacC2S", "MacS2C",
            "CompC2S", "CompS2C", "LangC2S", "LangS2C"};

        for (String field : fields) {
            int len = ByteBuffer.wrap(kexInit, pos, 4).getInt();
            String value = new String(Arrays.copyOfRange(kexInit, pos + 4, pos + 4 + len));
            System.out.println(label + " " + field + " (" + len + "): " + value);
            pos += 4 + len;
        }

        // FirstKexFollows
        int firstKexFollows = kexInit[pos] & 0xFF;
        System.out.println(label + " FirstKexFollows: " + firstKexFollows);
        pos++;

        // Reserved
        byte[] reserved = Arrays.copyOfRange(kexInit, pos, pos + 4);
        System.out.println(label + " Reserved: " + bytesToHex(reserved));
        pos += 4;

        // Remaining
        int remaining = kexInit.length - pos;
        System.out.println(label + " Remaining: " + remaining);
        if (remaining > 0) {
            System.out.println(label + " Remaining hex: " + bytesToHex(Arrays.copyOfRange(kexInit, pos, kexInit.length)));
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}
