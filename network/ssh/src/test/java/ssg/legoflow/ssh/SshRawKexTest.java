package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Simple raw SSH test to debug KEXDH_INIT issue.
 */
class SshRawKexTest {

    @Test
    void testRawKexWithOpenSsh() throws Exception {
        try (Socket socket = new Socket("localhost", 2222)) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            
            // Read server version
            BufferedReader reader = new BufferedReader(new InputStreamReader(in));
            String serverVersion = reader.readLine();
            System.out.println("Server version: " + serverVersion);
            
            // Send our version
            String clientVersion = "SSH-2.0-LegoFlow-1.0\n";
            out.write(clientVersion.getBytes(StandardCharsets.UTF_8));
            out.flush();
            System.out.println("Sent version: " + clientVersion.trim());
            
            // Read KEXINIT
            byte[] kexinit = readPacket(in);
            System.out.println("Received KEXINIT: " + kexinit.length + " bytes");
            
            // Build simple KEXDH_INIT (type 30)
            // For testing, just send a minimal packet
            byte[] kexdhInit = new byte[]{
                0x1e,  // type 30
                0x00, 0x00, 0x00, 0x41,  // length 65
                0x04,  // uncompressed point
                // 64 bytes of dummy point
            };
            for (int i = 5; i < kexdhInit.length; i++) {
                kexdhInit[i] = (byte)(i & 0xFF);
            }
            
            // Pad to 383 bytes payload
            byte[] padded = new byte[383];
            System.arraycopy(kexdhInit, 0, padded, 0, kexdhInit.length);
            
            // Send KEXDH_INIT with strict KEX padding
            sendPacket(out, padded);
            System.out.println("Sent KEXDH_INIT: " + padded.length + " bytes payload");
            
            // Wait for response
            Thread.sleep(1000);
            System.out.println("Socket available: " + in.available());
            
            if (in.available() > 0) {
                byte[] response = readPacket(in);
                System.out.println("Received response: " + response.length + " bytes, type=" + (response[0] & 0xFF));
            } else {
                System.out.println("No response received - server may have closed connection");
            }
        }
    }
    
    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        int paddingLen = 4; // minimum padding
        int packetLength = 1 + payload.length + paddingLen;
        byte[] packet = new byte[4 + packetLength];
        
        // packet_length
        packet[0] = (byte)((packetLength >> 24) & 0xFF);
        packet[1] = (byte)((packetLength >> 16) & 0xFF);
        packet[2] = (byte)((packetLength >> 8) & 0xFF);
        packet[3] = (byte)(packetLength & 0xFF);
        
        // padding_length
        packet[4] = (byte)paddingLen;
        
        // payload
        System.arraycopy(payload, 0, packet, 5, payload.length);
        
        // padding
        for (int i = 5 + payload.length; i < packet.length; i++) {
            packet[i] = (byte)(i & 0xFF);
        }
        
        out.write(packet);
        out.flush();
        System.out.println("Sent packet: " + packet.length + " bytes wire, " + payload.length + " bytes payload");
    }
    
    private byte[] readPacket(InputStream in) throws IOException {
        byte[] header = new byte[4];
        readExact(in, header);
        
        int packetLength = ((header[0] & 0xFF) << 24) |
                          ((header[1] & 0xFF) << 16) |
                          ((header[2] & 0xFF) << 8) |
                          (header[3] & 0xFF);
        
        byte[] packet = new byte[4 + packetLength];
        System.arraycopy(header, 0, packet, 0, 4);
        readExact(in, packet, 4, packetLength);
        
        return packet;
    }
    
    private void readExact(InputStream in, byte[] buf) throws IOException {
        readExact(in, buf, 0, buf.length);
    }
    
    private void readExact(InputStream in, byte[] buf, int offset, int length) throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int n = in.read(buf, offset + length - remaining, remaining);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            remaining -= n;
        }
    }
}
