package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.SshClientConfig;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransport;

import java.io.*;
import java.net.Socket;
import java.lang.reflect.*;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Deep wire comparison to find exact differences between OpenSSH and LegoFlow.
 */
class SshDeepWireComparisonTest {

    @Test
    void deepCompareKexInit() throws Exception {
        System.err.println("=== DEEP KEXINIT COMPARISON ===");
        
        // Capture OpenSSH KEXINIT
        byte[] opensshKexInit = captureOpenSshKexInit();
        System.err.println("OpenSSH KEXINIT: " + opensshKexInit.length + " bytes");
        
        // Capture LegoFlow KEXINIT
        byte[] legoflowKexInit = captureLegoFlowKexInit();
        System.err.println("LegoFlow KEXINIT: " + legoflowKexInit.length + " bytes");
        
        // Parse and compare fields
        parseAndCompareKexInit("OpenSSH", opensshKexInit);
        parseAndCompareKexInit("LegoFlow", legoflowKexInit);
        
        // Byte-by-byte comparison
        System.err.println();
        System.err.println("=== BYTE-BY-BYTE COMPARISON ===");
        int minLen = Math.min(opensshKexInit.length, legoflowKexInit.length);
        int diffCount = 0;
        for (int i = 0; i < minLen; i++) {
            if (opensshKexInit[i] != legoflowKexInit[i]) {
                if (diffCount < 30) {
                    System.err.printf("Byte %d: OpenSSH=%02x LegoFlow=%02x%n", i, opensshKexInit[i] & 0xFF, legoflowKexInit[i] & 0xFF);
                }
                diffCount++;
            }
        }
        System.err.printf("Total differences: %d (length diff: %d)%n", diffCount, Math.abs(opensshKexInit.length - legoflowKexInit.length));
    }
    
    private byte[] captureOpenSshKexInit() throws Exception {
        // Use a subprocess to capture OpenSSH's KEXINIT
        String script = buildKexInitCaptureScript();
        ProcessBuilder pb = new ProcessBuilder("python3", "-c", script);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        StringBuilder output = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            output.append(line).append("\n");
        }
        
        int exitCode = proc.waitFor();
        
        // Parse the KEXINIT hex from output
        String outputStr = output.toString();
        int hexStart = outputStr.indexOf("KEXINIT_HEX=");
        if (hexStart >= 0) {
            int eqPos = outputStr.indexOf("=", hexStart);
            String hexStr = outputStr.substring(eqPos + 1).trim();
            return hexStringToBytes(hexStr);
        }
        
        System.err.println("Python output: " + outputStr);
        return new byte[0];
    }
    
    private String buildKexInitCaptureScript() {
        return "import socket, struct, hashlib, random\\n" +
               "s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\\n" +
               "s.connect(('127.0.0.1', 2222))\\n" +
               "s.settimeout(10)\\n" +
               "# Read server banner\\n" +
               "banner = b''\\n" +
               "while b'\\n' not in banner:\\n" +
               "    chunk = s.recv(1)\\n" +
               "    if not chunk: break\\n" +
               "    banner += chunk\\n" +
               "# Send OpenSSH-style banner\\n" +
               "s.sendall(b'SSH-2.0-OpenSSH_10.3p1 LibreSSL 3.3.6\\r\\n')\\n" +
               "# Read server KEXINIT\\n" +
               "header = s.recv(4)\\n" +
               "pkt_len = struct.unpack('>I', header)[0]\\n" +
               "packet = header + s.recv(pkt_len)\\n" +
               "pad_len = packet[4]\\n" +
               "payload = packet[5:5+pkt_len]\\n" +
               "print('KEXINIT_LEN=' + str(len(packet)))\\n" +
               "print('KEXINIT_HEX=' + payload.hex())\\n" +
               "s.close()";
    }
    
    private byte[] captureLegoFlowKexInit() throws Exception {
        SshClient client = new SshClient(SshClientConfig.builder().build());
        try {
            Field socketField = SshClient.class.getDeclaredField("transport");
            socketField.setAccessible(true);
            SshTransport transport = (SshTransport) socketField.get(client);
            
            Field localKexInitField = SshTransport.class.getDeclaredField("localKexInit");
            localKexInitField.setAccessible(true);
            KexInit localKex = (KexInit) localKexInitField.get(transport);
            
            if (localKex != null) {
                return localKex.encode(true);
            }
        } catch (Exception e) {
            System.err.println("Error: " + e);
        }
        return new byte[0];
    }
    
    private void parseAndCompareKexInit(String label, byte[] kexInit) {
        System.err.println();
        System.err.println(label + " KEXINIT analysis:");
        if (kexInit.length < 20) {
            System.err.println("  Too short");
            return;
        }
        
        int pktLen = (kexInit[0] << 24) | (kexInit[1] << 16) | (kexInit[2] << 8) | kexInit[3];
        int padLen = kexInit[4];
        byte[] payload = Arrays.copyOfRange(kexInit, 5, 5 + pktLen);
        
        System.err.println("  Packet length: " + pktLen);
        System.err.println("  Padding length: " + padLen);
        System.err.println("  Payload length: " + payload.length);
        System.err.println("  First byte (msg type): " + (payload[0] & 0xFF));
        
        // Parse cookie (16 bytes after msg type)
        byte[] cookie = Arrays.copyOfRange(payload, 1, 17);
        System.err.println("  Cookie: " + bytesToHex(cookie));
        
        // Parse algorithm lists
        int pos = 17;
        try {
            pos = parseLengthPrefixedString(payload, pos, "kex_algorithms");
            pos = parseLengthPrefixedString(payload, pos, "host_key_algorithms");
            pos = parseLengthPrefixedString(payload, pos, "cipher_c2s");
            pos = parseLengthPrefixedString(payload, pos, "cipher_s2c");
            pos = parseLengthPrefixedString(payload, pos, "mac_c2s");
            pos = parseLengthPrefixedString(payload, pos, "mac_s2c");
            pos = parseLengthPrefixedString(payload, pos, "comp_c2s");
            pos = parseLengthPrefixedString(payload, pos, "comp_s2c");
            
            // first_kex_packet_follows
            if (pos < payload.length) {
                int firstKex = payload[pos] & 0xFF;
                System.err.println("  first_kex_packet_follows: " + firstKex);
                pos++;
            }
            
            // reserved (4 bytes)
            if (pos + 4 <= payload.length) {
                byte[] reserved = Arrays.copyOfRange(payload, pos, pos + 4);
                System.err.println("  reserved: " + bytesToHex(reserved));
            }
        } catch (Exception e) {
            System.err.println("  Parse error at pos " + pos + ": " + e.getMessage());
        }
    }
    
    private int parseLengthPrefixedString(byte[] data, int pos, String name) {
        if (pos + 4 > data.length) throw new RuntimeException("Unexpected end");
        int len = (data[pos] << 24) | (data[pos + 1] << 16) | (data[pos + 2] << 8) | data[pos + 3];
        pos += 4;
        if (pos + len > data.length) throw new RuntimeException("String extends beyond data");
        String value = new String(data, pos, len);
        System.err.println("  " + name + ": " + value.substring(0, Math.min(100, value.length())) + (value.length() > 100 ? "..." : ""));
        return pos + len;
    }
    
    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x ", b));
        }
        return sb.toString().trim();
    }
    
    private byte[] hexStringToBytes(String hex) {
        hex = hex.replace(" ", "");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
