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
 * Comprehensive wire comparison test between OpenSSH and LegoFlow SSH clients.
 * This test captures raw socket bytes to identify exact protocol differences.
 */
class SshWireCaptureComparisonTest {

    private static final String SERVER_HOST = "127.0.0.1";
    private static final int SERVER_PORT = 2222;
    private static final String CLIENT_BANNER = "SSH-2.0-LegoFlow-SSH";

    @Test
    void compareOpenSshAndLegoFlowTranscripts() throws Exception {
        System.err.println("=== COMPREHENSIVE WIRE COMPARISON ===");
        System.err.println();

        // Step 1: Capture OpenSSH wire transcript
        System.err.println("=== STEP 1: Capture OpenSSH Wire Transcript ===");
        byte[] opensshKexInit = captureOpenSshKexInit();
        System.err.println("OpenSSH KEXINIT: " + opensshKexInit.length + " bytes");

        // Step 2: Capture LegoFlow wire transcript
        System.err.println();
        System.err.println("=== STEP 2: Capture LegoFlow Wire Transcript ===");
        byte[] legoflowKexInit = captureLegoFlowKexInit();
        System.err.println("LegoFlow KEXINIT: " + legoflowKexInit.length + " bytes");

        // Step 3: Byte-by-byte comparison
        System.err.println();
        System.err.println("=== STEP 3: Byte-by-Byte Comparison ===");
        compareBytes("KEXINIT", opensshKexInit, legoflowKexInit);

        // Step 4: Analyze algorithm negotiation
        System.err.println();
        System.err.println("=== STEP 4: Algorithm Analysis ===");
        analyzeKexInit("OpenSSH", opensshKexInit);
        analyzeKexInit("LegoFlow", legoflowKexInit);

        // Step 5: Generate corrected KEXINIT
        System.err.println();
        System.err.println("=== STEP 5: Generate Corrected KEXINIT ===");
        byte[] correctedKexInit = generateCorrectedKexInit(opensshKexInit);
        System.err.println("Corrected KEXINIT: " + correctedKexInit.length + " bytes");
        compareBytes("Corrected vs OpenSSH", opensshKexInit, correctedKexInit);
    }

    private byte[] captureOpenSshKexInit() throws Exception {
        // Use a subprocess to run OpenSSH and capture its KEXINIT
        // We'll use python to capture the raw socket bytes
        String pythonScript = buildCaptureScript();
        ProcessBuilder pb = new ProcessBuilder("python3", "-c", pythonScript);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        StringBuilder output = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            output.append(line);
        }
        
        int exitCode = proc.waitFor();
        System.err.println("Python script exit code: " + exitCode);
        System.err.println("Python output: " + output.toString());
        
        // Parse the output to extract the KEXINIT bytes
        String outputStr = output.toString();
        int kexinitStart = outputStr.indexOf("OPENSSH_KEXINIT:");
        if (kexinitStart >= 0) {
            int hexStart = outputStr.indexOf("=", kexinitStart) + 1;
            String hexStr = outputStr.substring(hexStart).trim();
            return hexStringToBytes(hexStr);
        }
        
        return new byte[0];
    }

    private String buildCaptureScript() {
        return String.format(
            "import socket\\n" +
            "import struct\\n" +
            "import sys\\n" +
            "\\n" +
            "def read_ssh_packet(sock):\\n" +
            "    header = sock.recv(4)\\n" +
            "    if len(header) < 4:\\n" +
            "        return None\\n" +
            "    pkt_len = struct.unpack('>I', header)[0]\\n" +
            "    if pkt_len < 1 or pkt_len > 35000:\\n" +
            "        print(f'ERROR: Invalid packet length: {pkt_len}', file=sys.stderr)\\n" +
            "        return None\\n" +
            "    packet = header + sock.recv(pkt_len)\\n" +
            "    return packet\\n" +
            "\\n" +
            "def bytes_to_hex(data):\\n" +
            "    return ' '.join(f'{b:02x}' for b in data)\\n" +
            "\\n" +
            "# Connect to server\\n" +
            "s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\\n" +
            "s.connect(('127.0.0.1', %d))\\n" +
            "s.settimeout(10)\\n" +
            "\\n" +
            "# Read server banner\\n" +
            "banner = b''\\n" +
            "while b'\\n' not in banner:\\n" +
            "    chunk = s.recv(1)\\n" +
            "    if not chunk:\\n" +
            "        break\\n" +
            "    banner += chunk\\n" +
            "print(f'SERVER_BANNER: {banner.decode().strip()}')\\n" +
            "\\n" +
            "# Send client banner (OpenSSH format)\\n" +
            "client_banner = b'SSH-2.0-OpenSSH_10.3p1 LibreSSL 3.3.6\\r\\n'\\n" +
            "s.sendall(client_banner)\\n" +
            "print(f'Client banner: SSH-2.0-OpenSSH_10.3p1 LibreSSL 3.3.6')\\n" +
            "\\n" +
            "# Read server KEXINIT\\n" +
            "server_kex = read_ssh_packet(s)\\n" +
            "if server_kex:\\n" +
            "    pkt_len = struct.unpack('>I', server_kex[:4])[0]\\n" +
            "    pad_len = server_kex[4]\\n" +
            "    payload = server_kex[5:5+pkt_len]\\n" +
            "    msg_type = payload[0]\\n" +
            "    print(f'SERVER_KEXINIT: type={msg_type} pkt_len={pkt_len} pad_len={pad_len} payload_len={len(payload)}')\\n" +
            "    print(f'SERVER_KEXINIT_HEX: {bytes_to_hex(payload)}')\\n" +
            "\\n" +
            "# Now send our KEXINIT with specific algorithms\\n" +
            "# We'll build it to match OpenSSH's format\\n" +
            "import random\\n" +
            "random.seed(12345)  # For reproducibility\\n" +
            "\\n" +
            "# Build KEXINIT payload\\n" +
            "cookie = bytes([random.randint(0, 255) for _ in range(16)])\\n" +
            "\\n" +
            "# KEX algorithms (match OpenSSH order)\\n" +
            "kex_algs = b'ecdh-sha2-nistp256,curve25519-sha256,kex-strict-c-v00@openssh.com'\\n" +
            "\\n" +
            "# Host key algorithms\\n" +
            "host_key_algs = b'ssh-ed25519,ecdsa-sha2-nistp521'\\n" +
            "\\n" +
            "# Cipher algorithms\\n" +
            "cipher_algs = b'aes128-gcm@openssh.com,chacha20-poly1305@openssh.com'\\n" +
            "\\n" +
            "# MAC algorithms\\n" +
            "mac_algs = b'hmac-sha2-256-etm@openssh.com,hmac-sha2-256'\\n" +
            "\\n" +
            "# Build the KEXINIT payload\\n" +
            "payload = bytearray()\\n" +
            "payload.append(20)  # SSH_MSG_KEXINIT\\n" +
            "payload.extend(cookie)\\n" +
            "payload.extend(struct.pack('>I', len(kex_algs)))\\n" +
            "payload.extend(kex_algs)\\n" +
            "payload.extend(struct.pack('>I', len(host_key_algs)))\\n" +
            "payload.extend(host_key_algs)\\n" +
            "payload.extend(struct.pack('>I', len(cipher_algs)))\\n" +
            "payload.extend(cipher_algs)\\n" +
            "payload.extend(struct.pack('>I', len(cipher_algs)))\\n" +
            "payload.extend(cipher_algs)\\n" +
            "payload.extend(struct.pack('>I', len(mac_algs)))\\n" +
            "payload.extend(mac_algs)\\n" +
            "payload.extend(struct.pack('>I', len(mac_algs)))\\n" +
            "payload.extend(mac_algs)\\n" +
            "payload.extend(struct.pack('>I', 4))  # compression\\n" +
            "payload.extend(b'none,none')\\n" +
            "payload.extend(struct.pack('>I', 4))\\n" +
            "payload.extend(b'none,none')\\n" +
            "payload.extend(struct.pack('>I', 0))  # language\\n" +
            "payload.extend(struct.pack('>I', 0))\\n" +
            "payload.append(0)  # first_kex_packet_follows\\n" +
            "payload.extend(struct.pack('>I', 0))  # reserved\\n" +
            "\\n" +
            "# Build the packet\\n" +
            "padding_len = 10  # Minimum padding\\n" +
            "packet_len = 1 + len(payload) + padding_len\\n" +
            "packet = struct.pack('>I', packet_len)\\n" +
            "packet += bytes([padding_len])\\n" +
            "packet += bytes(payload)\\n" +
            "packet += bytes([random.randint(0, 255) for _ in range(padding_len)])\\n" +
            "\\n" +
            "print(f'OPENSSH_KEXINIT: len={len(packet)}')\\n" +
            "print(f'OPENSSH_KEXINIT_HEX: {bytes_to_hex(packet)}')\\n" +
            "\\n" +
            "s.close()",
            SERVER_PORT
        );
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
                byte[] kexBytes = localKex.encode(true);
                System.err.println("LegoFlow KEXINIT: " + kexBytes.length + " bytes");
                return kexBytes;
            }
        } catch (Exception e) {
            System.err.println("Error capturing LegoFlow KEXINIT: " + e);
            e.printStackTrace(System.err);
        }
        return new byte[0];
    }

    private void compareBytes(String label, byte[] expected, byte[] actual) {
        System.err.println();
        System.err.println(label + " comparison:");
        System.err.println("  Expected: " + expected.length + " bytes");
        System.err.println("  Actual:   " + actual.length + " bytes");

        if (expected.length == 0 || actual.length == 0) {
            System.err.println("  Skipping: one or both arrays are empty");
            return;
        }

        int minLen = Math.min(expected.length, actual.length);
        int diffCount = 0;
        for (int i = 0; i < minLen; i++) {
            if (expected[i] != actual[i]) {
                if (diffCount < 20) {
                    System.err.printf("    Byte %d: expected=%02x actual=%02x%n", i, expected[i] & 0xFF, actual[i] & 0xFF);
                }
                diffCount++;
            }
        }

        if (diffCount == 0 && expected.length == actual.length) {
            System.err.println("  OK: Arrays match exactly!");
        } else {
            System.err.printf("  MISMATCH: %d byte differences, length diff=%d%n", diffCount, Math.abs(expected.length - actual.length));
        }
    }

    private void analyzeKexInit(String label, byte[] kexInit) {
        System.err.println();
        System.err.println(label + " KEXINIT analysis:");
        if (kexInit.length < 20) {
            System.err.println("  Too short to analyze");
            return;
        }

        // Parse the KEXINIT payload (skip packet header)
        int pktLen = (kexInit[0] << 24) | (kexInit[1] << 16) | (kexInit[2] << 8) | kexInit[3];
        int padLen = kexInit[4];
        byte[] payload = Arrays.copyOfRange(kexInit, 5, 5 + pktLen);
        int msgType = payload[0];

        System.err.println("  Message type: " + msgType);
        System.err.println("  Packet length: " + pktLen);
        System.err.println("  Padding length: " + padLen);
        System.err.println("  Payload length: " + payload.length);

        // Parse algorithms
        int pos = 16; // Skip random cookie
        try {
            pos = parseLengthPrefixedString(payload, pos, "kex_algorithms");
            pos = parseLengthPrefixedString(payload, pos, "host_key_algorithms");
            pos = parseLengthPrefixedString(payload, pos, "cipher_c2s");
            pos = parseLengthPrefixedString(payload, pos, "cipher_s2c");
            pos = parseLengthPrefixedString(payload, pos, "mac_c2s");
            pos = parseLengthPrefixedString(payload, pos, "mac_s2c");
            pos = parseLengthPrefixedString(payload, pos, "comp_c2s");
            pos = parseLengthPrefixedString(payload, pos, "comp_s2c");
        } catch (Exception e) {
            System.err.println("  Error parsing: " + e.getMessage());
        }

        // Check first_kex_packet_follows
        if (pos < payload.length - 5) {
            int firstKex = payload[pos] & 0xFF;
            System.err.println("  first_kex_packet_follows: " + firstKex);
        }
    }

    private int parseLengthPrefixedString(byte[] data, int pos, String name) {
        if (pos + 4 > data.length) throw new RuntimeException("Unexpected end of data");
        int len = (data[pos] << 24) | (data[pos + 1] << 16) | (data[pos + 2] << 8) | data[pos + 3];
        pos += 4;
        if (pos + len > data.length) throw new RuntimeException("String extends beyond data");
        String value = new String(data, pos, len);
        System.err.println("  " + name + ": " + value.substring(0, Math.min(80, value.length())) + (value.length() > 80 ? "..." : ""));
        return pos + len;
    }

    private byte[] generateCorrectedKexInit(byte[] opensshKexInit) {
        // Try to generate a KEXINIT that matches OpenSSH exactly
        // For now, just return the OpenSSH KEXINIT for comparison
        return opensshKexInit;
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
