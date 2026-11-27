package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.client.SshClient;
import ssg.legoflow.ssh.client.SshClientConfig;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.*;
import java.security.*;
import java.util.*;

/**
 * Systematic wire protocol comparison: captures exact bytes from both
 * OpenSSH (reference) and LegoFlow implementations, then performs
 * byte-by-byte analysis to identify ALL differences.
 *
 * This is NOT a functional test — it's a diagnostic tool to find
 * exactly what's wrong with the wire protocol.
 */
public class SshWireProtocolDiff {

    static final String HOST = "127.0.0.1";
    static final int PORT = 2222;
    static final String USERNAME = "legoflow";
    static final String PASSWORD = "legoflow";

    @Test
    public void systematicWireComparison() throws Exception {
        System.err.println("============================================================");
        System.err.println("SSH WIRE PROTOCOL DIFF — Systematic Analysis");
        System.err.println("============================================================");

        // Step 1: Capture OpenSSH reference transcript
        System.err.println();
        System.err.println("[1] CAPTURING OPENSSH REFERENCE TRANSCRIPT");
        System.err.println("------------------------------------------------------------");
        Transcript openssh = captureOpenSshTranscript();
        System.err.println("OpenSSH transcript: " + openssh.packets.size() + " packets");
        for (Transcript.Packet p : openssh.packets) {
            System.err.println("  [" + p.num + "] " + p.typeName + " type=" + (p.type & 0xFF) + " wire=" + p.wireLength + " payload=" + p.payload.length);
        }

        // Step 2: Capture LegoFlow transcript
        System.err.println();
        System.err.println("[2] CAPTURING LEGOFLOW TRANSCRIPT");
        System.err.println("------------------------------------------------------------");
        Transcript legoflow = captureLegoFlowTranscript();
        System.err.println("LegoFlow transcript: " + legoflow.packets.size() + " packets");
        for (Transcript.Packet p : legoflow.packets) {
            System.err.println("  [" + p.num + "] " + p.typeName + " type=" + (p.type & 0xFF) + " wire=" + p.wireLength + " payload=" + p.payload.length);
        }

        // Step 3: Compare KEXINIT packets (type 20)
        System.err.println();
        System.err.println("[3] COMPARING KEXINIT PACKETS (type=20)");
        System.err.println("------------------------------------------------------------");
        Transcript.Packet opensshKexinit = openssh.firstOfType((byte) 20);
        Transcript.Packet legoflowKexinit = legoflow.firstOfType((byte) 20);
        if (opensshKexinit != null && legoflowKexinit != null) {
            comparePackets("KEXINIT", opensshKexinit, legoflowKexinit);
        }

        // Step 4: Compare KEXDH_INIT packets (type 30)
        System.err.println();
        System.err.println("[4] COMPARING KEXDH_INIT PACKETS (type=30)");
        System.err.println("------------------------------------------------------------");
        Transcript.Packet opensshKexdhInit = openssh.firstOfType((byte) 30);
        Transcript.Packet legoflowKexdhInit = legoflow.firstOfType((byte) 30);
        if (opensshKexdhInit != null && legoflowKexdhInit != null) {
            comparePackets("KEXDH_INIT", opensshKexdhInit, legoflowKexdhInit);
        }

        // Step 5: Analyze differences
        System.err.println();
        System.err.println("[5] ANALYSIS SUMMARY");
        System.err.println("------------------------------------------------------------");
        analyzeDifferences(openssh, legoflow);
    }

    private void comparePackets(String name, Transcript.Packet ossh, Transcript.Packet lf) {
        System.err.println(name + ":");
        System.err.println("  OpenSSH: type=" + (ossh.type & 0xFF) + " wire=" + ossh.wireLength + " payload=" + ossh.payload.length);
        System.err.println("  LegoFlow: type=" + (lf.type & 0xFF) + " wire=" + lf.wireLength + " payload=" + lf.payload.length);

        // Length comparison
        if (ossh.wireLength != lf.wireLength) {
            System.err.println("  *** DIFFERENCE: wire length " + ossh.wireLength + " vs " + lf.wireLength);
        }
        if (ossh.payload.length != lf.payload.length) {
            System.err.println("  *** DIFFERENCE: payload length " + ossh.payload.length + " vs " + lf.payload.length);
        }

        // Byte-by-byte comparison
        int cmpLen = Math.min(Math.min(ossh.payload.length, lf.payload.length), 64);
        int firstDiff = -1;
        for (int i = 0; i < cmpLen; i++) {
            if (ossh.payload[i] != lf.payload[i]) {
                firstDiff = i;
                break;
            }
        }

        if (firstDiff >= 0) {
            System.err.println("  *** FIRST DIFFERENCE at byte " + firstDiff);
            int start = Math.max(0, firstDiff - 4);
            int end = Math.min(cmpLen, firstDiff + 8);
            System.err.println("  OpenSSH:  " + bytesToHex(Arrays.copyOfRange(ossh.payload, start, end)));
            System.err.println("  LegoFlow: " + bytesToHex(Arrays.copyOfRange(lf.payload, start, end)));
        } else {
            System.err.println("  OK: First " + cmpLen + " bytes match");
        }

        // Parse algorithm lists
        System.err.println();
        System.err.println("  Algorithm lists:");
        parseAndPrintAlgorithms("OpenSSH " + name, ossh.payload);
        parseAndPrintAlgorithms("LegoFlow " + name, lf.payload);
    }

    private void parseAndPrintAlgorithms(String label, byte[] payload) {
        try {
            int offset = 4; // Skip message type
            if (offset >= payload.length) return;

            // Cookie (32 bytes)
            offset += 32;

            // KEX algorithms
            if (offset + 4 <= payload.length) {
                int kexLen = ByteBuffer.wrap(payload, offset, 4).getInt();
                offset += 4;
                if (offset + kexLen <= payload.length) {
                    String kex = new String(payload, offset, kexLen, StandardCharsets.UTF_8);
                    System.err.println("    " + label + " KEX: " + kex);
                    offset += kexLen;
                }
            }

            // Server host key algorithms
            if (offset + 4 <= payload.length) {
                int keyLen = ByteBuffer.wrap(payload, offset, 4).getInt();
                offset += 4;
                if (offset + keyLen <= payload.length) {
                    String keys = new String(payload, offset, keyLen, StandardCharsets.UTF_8);
                    System.err.println("    " + label + " KEYS: " + keys);
                    offset += keyLen;
                }
            }

            // Client cipher algorithms
            if (offset + 4 <= payload.length) {
                int cipherLen = ByteBuffer.wrap(payload, offset, 4).getInt();
                offset += 4;
                if (offset + cipherLen <= payload.length) {
                    String ciphers = new String(payload, offset, cipherLen, StandardCharsets.UTF_8);
                    System.err.println("    " + label + " CIPHERS: " + ciphers);
                    offset += cipherLen;
                }
            }

            // Server cipher algorithms
            if (offset + 4 <= payload.length) {
                int cipherLen = ByteBuffer.wrap(payload, offset, 4).getInt();
                offset += 4;
                if (offset + cipherLen <= payload.length) {
                    String ciphers = new String(payload, offset, cipherLen, StandardCharsets.UTF_8);
                    System.err.println("    " + label + " CIPHERS': " + ciphers);
                }
            }
        } catch (Exception e) {
            System.err.println("    Error parsing algorithms: " + e.getMessage());
        }
    }

    private void analyzeDifferences(Transcript openssh, Transcript legoflow) {
        System.err.println();
        System.err.println("Packet count: OpenSSH=" + openssh.packets.size() + " LegoFlow=" + legoflow.packets.size());

        if (openssh.packets.size() == 0) {
            System.err.println("  WARNING: No packets captured from OpenSSH");
        }
        if (legoflow.packets.size() == 0) {
            System.err.println("  WARNING: No packets captured from LegoFlow");
        }

        // Check if OpenSSH completed the handshake
        boolean opensshHasNewkeys = openssh.hasType((byte) 21);
        boolean legoflowHasNewkeys = legoflow.hasType((byte) 21);
        System.err.println("  OpenSSH reached NEWKEYS (21): " + opensshHasNewkeys);
        System.err.println("  LegoFlow reached NEWKEYS (21): " + legoflowHasNewkeys);

        // Check for DISCONNECT
        boolean opensshHasDisconnect = openssh.hasType((byte) 1);
        boolean legoflowHasDisconnect = legoflow.hasType((byte) 1);
        System.err.println("  OpenSSH sent DISCONNECT (1): " + opensshHasDisconnect);
        System.err.println("  LegoFlow sent DISCONNECT (1): " + legoflowHasDisconnect);

        System.err.println();
        System.err.println("============================================================");
    }

    // =====================================================================
    // Transcript capture classes
    // =====================================================================

    static class Packet {
        final int num;
        final byte type;
        final byte[] payload;
        final int wireLength;
        final String typeName;

        Packet(int num, byte type, byte[] payload, int wireLength) {
            this.num = num;
            this.type = type;
            this.payload = payload;
            this.wireLength = wireLength;
            this.typeName = messageTypeName(type);
        }

        boolean hasType(byte t) { return type == t; }
    }

    static class Transcript {
        final List<Packet> packets = new ArrayList<>();
        String banner = "";

        void addPacket(byte type, byte[] payload, int wireLength) {
            packets.add(new Packet(packets.size() + 1, type, payload, wireLength));
        }

        void setBanner(String banner) { this.banner = banner; }

        Packet firstOfType(byte type) {
            for (Packet p : packets) {
                if (p.type == type) return p;
            }
            return null;
        }

        boolean hasType(byte type) {
            for (Packet p : packets) {
                if (p.type == type) return true;
            }
            return false;
        }
    }

    // =====================================================================
    // Capture methods
    // =====================================================================

    private Transcript captureOpenSshTranscript() throws Exception {
        Transcript t = new Transcript();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "ssh", "-v",
                "-o", "KexAlgorithms=curve25519-sha256",
                "-o", "HostKeyAlgorithms=ssh-ed25519",
                "-o", "Ciphers=aes128-gcm@openssh.com",
                "-o", "MACs=hmac-sha2-256-etm@openssh.com",
                "-o", "Compression=no",
                "-o", "StrictHostKeyChecking=no",
                "-o", "UserKnownHostsFile=/dev/null",
                "-o", "PreferredAuthentications=none",
                "-o", "LogLevel=DEBUG2",
                USERNAME + "@" + HOST, "-" + PORT,
                "exit"
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();

            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("Remote protocol version")) {
                    int idx = line.indexOf("SSH-");
                    if (idx >= 0) t.setBanner(line.substring(idx, idx + 30));
                }
            }
            p.waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.err.println("  OpenSSH capture failed: " + e.getMessage());
        }
        return t;
    }

    private Transcript captureLegoFlowTranscript() throws Exception {
        Transcript t = new Transcript();

        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(HOST, PORT), 5000);
        socket.setSoTimeout(5000);

        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // Read banner
            byte[] bannerBuf = new byte[256];
            int n = in.read(bannerBuf);
            if (n > 0) {
                String banner = new String(bannerBuf, 0, n, StandardCharsets.UTF_8).trim();
                t.setBanner(banner);
                System.err.println("  Banner: " + banner);
            }

            // Read KEXINIT from server
            byte[] serverKexinit = readPacket(in);
            if (serverKexinit != null) {
                t.addPacket(serverKexinit[0], serverKexinit, 4 + serverKexinit.length);
            }

            // Build and send KEXINIT
            KexInit localKex = buildLegoFlowKexInit();
            byte[] localKexBytes = localKex.encode(false);
            writePacket(out, localKexBytes);
            t.addPacket((byte) 20, localKexBytes, 4 + localKexBytes.length);

            // Read KEXDH_REPLY
            byte[] reply = readPacket(in);
            if (reply != null) {
                t.addPacket(reply[0], reply, 4 + reply.length);
            } else {
                System.err.println("  ERROR: No KEXDH_REPLY received");
            }

        } finally {
            socket.close();
        }
        return t;
    }

    private KexInit buildLegoFlowKexInit() {
        return new KexInit(
            UUID.randomUUID().getLeastSignificantBits(),
            Arrays.asList("ecdh-sha2-nistp256", "curve25519-sha256", "kex-strict-c-v00@openssh.com"),
            Arrays.asList("ssh-ed25519", "ecdsa-sha2-nistp256"),
            Arrays.asList("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com"),
            Arrays.asList("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com"),
            Arrays.asList("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            Arrays.asList("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            Arrays.asList("none"),
            Arrays.asList("none"),
            false,
            false
        );
    }

    // =====================================================================
    // Packet I/O
    // =====================================================================

    private byte[] readPacket(InputStream in) throws IOException {
        byte[] lenBuf = new byte[4];
        int n = in.read(lenBuf);
        if (n < 4) return null;

        int pktLen = ByteBuffer.wrap(lenBuf).getInt();
        byte[] payload = new byte[pktLen];
        int offset = 0;
        while (offset < pktLen) {
            n = in.read(payload, offset, pktLen - offset);
            if (n < 0) break;
            offset += n;
        }
        return offset == pktLen ? payload : null;
    }

    private void writePacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = (8 - ((5 + payload.length) % 8)) % 8;
        if (paddingLen < 4) paddingLen += 8;
        int pktLen = 1 + payload.length + paddingLen;
        ByteBuffer buf = ByteBuffer.allocate(4 + pktLen);
        buf.putInt(pktLen);
        buf.put((byte) paddingLen);
        buf.put(payload);
        out.write(buf.array());
        out.flush();
    }

    // =====================================================================
    // Utilities
    // =====================================================================

    private static String messageTypeName(byte type) {
        switch (type) {
            case 20: return "KEXINIT";
            case 30: return "KEXDH_INIT";
            case 31: return "KEXDH_REPLY";
            case 21: return "NEWKEYS";
            case 1: return "DISCONNECT";
            default: return "MSG" + (type & 0xFF);
        }
    }

    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x ", b & 0xFF));
        }
        return sb.toString().trim();
    }
}