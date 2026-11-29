package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Capture OpenSSH's KEXINIT wire format and compare with ours.
 */
public class SshOpenSshKexInitCaptureTest {

    @Test
    void captureOpenSshKexInit() throws Exception {
        System.out.println("=== Capturing OpenSSH Server KEXINIT ===");

        Socket sock = new Socket("127.0.0.1", 2222);
        sock.setSoTimeout(15000);
        OutputStream out = sock.getOutputStream();
        InputStream in = sock.getInputStream();

        // Send client version
        out.write("SSH-2.0-OpenSSH_10.3\r\n".getBytes());
        out.flush();

        // Read version line using raw bytes
        ByteArrayOutputStream versionBaos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') continue;
            if (b == '\n') break;
            versionBaos.write(b);
        }
        String version = versionBaos.toString("ASCII").trim();
        System.out.println("Server version: " + version);

        // Wait a bit for server to send KEXINIT
        Thread.sleep(500);

        // Read available data
        byte[] data = new byte[4096];
        int totalRead = 0;
        int available = in.available();
        System.out.println("Available bytes: " + available);

        while (totalRead < data.length) {
            int toRead = Math.min(data.length - totalRead, in.available());
            if (toRead == 0) {
                // No data available, wait a bit
                Thread.sleep(100);
                toRead = Math.min(data.length - totalRead, 1024);
                int n = in.read(data, totalRead, toRead);
                if (n < 0) break;
                totalRead += n;
            } else {
                int n = in.read(data, totalRead, toRead);
                if (n < 0) break;
                totalRead += n;
            }
            if (totalRead >= 100) break; // Read enough for KEXINIT
        }

        System.out.println("Total data read: " + totalRead);
        byte[] payloadWithPadding = Arrays.copyOf(data, totalRead);

        // Parse packet header
        int packetLength = ByteBuffer.wrap(payloadWithPadding, 0, 4).getInt();
        int padLen = payloadWithPadding[4] & 0xFF;
        System.out.println("Server KEXINIT packet_length: " + packetLength);
        System.out.println("Server KEXINIT padding_length: " + padLen);

        // Parse KEXINIT payload (skip 5-byte packet header: 4 length + 1 padding_length)
        System.out.println("Server KEXINIT first 60 bytes: " + bytesToHex(Arrays.copyOf(payloadWithPadding, Math.min(60, totalRead))));

        // Parse the format from the payload (skip packet header)
        int pos = 5; // Skip packet header (4 bytes length + 1 byte padding_length)

        // Message type
        int msgType = payloadWithPadding[pos] & 0xFF;
        System.out.println("Message type: " + msgType);
        pos++;

        // Cookie (16 bytes)
        byte[] cookie = Arrays.copyOfRange(payloadWithPadding, pos, pos + 16);
        System.out.println("Cookie: " + bytesToHex(cookie));
        pos += 16;

        // Parse each list
        String[] fields = {"KexAlgorithms", "HostKeyAlgorithms",
            "EncC2S", "EncS2C", "MacC2S", "MacS2C",
            "CompC2S", "CompS2C", "LangC2S", "LangS2C"};

        for (String field : fields) {
            int len = ByteBuffer.wrap(payloadWithPadding, pos, 4).getInt();
            String value = new String(Arrays.copyOfRange(payloadWithPadding, pos + 4, pos + 4 + len));
            System.out.println(field + " (" + len + "): " + value);
            pos += 4 + len;
        }

        // FirstKexFollows
        int firstKexFollows = payloadWithPadding[pos] & 0xFF;
        System.out.println("FirstKexFollows: " + firstKexFollows);
        pos++;

        // Reserved (4 bytes)
        byte[] reserved = Arrays.copyOfRange(payloadWithPadding, pos, pos + 4);
        System.out.println("Reserved: " + bytesToHex(reserved));
        pos += 4;

        // Remaining bytes (includes padding)
        int remaining = payloadWithPadding.length - pos;
        System.out.println("Remaining bytes after reserved: " + remaining);
        if (remaining > 0) {
            System.out.println("Remaining hex: " + bytesToHex(Arrays.copyOfRange(payloadWithPadding, pos, payloadWithPadding.length)));
        }

        System.out.println("\n=== Capturing Our KEXINIT ===");
        KexInit ourKexInit = KexInit.defaultKexInit();
        byte[] ourEncoded = ourKexInit.encode(true);
        System.out.println("Our KEXINIT length: " + ourEncoded.length);
        System.out.println("Our KEXINIT first 60 bytes: " + bytesToHex(Arrays.copyOf(ourEncoded, 60)));
        System.out.println("Our KEXINIT last 20 bytes: " + bytesToHex(Arrays.copyOfRange(ourEncoded, ourEncoded.length - 20, ourEncoded.length)));

        // Compare
        System.out.println("\n=== Comparison ===");
        System.out.println("Server length: " + totalRead);
        System.out.println("Our length: " + ourEncoded.length);
        System.out.println("Length difference: " + (totalRead - ourEncoded.length));

        sock.close();
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}
