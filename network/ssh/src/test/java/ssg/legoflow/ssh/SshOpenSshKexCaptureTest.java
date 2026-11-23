package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;
import ssg.legoflow.ssh.transport.SshTransport;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Capture exact OpenSSH client packets and compare with our implementation.
 */
public class SshOpenSshKexCaptureTest {

    @Test
    public void testCaptureOpenSshPackets() throws Exception {
        // Start a proxy to capture packets
        // For now, just connect and capture what we send
        
        Socket socket = new Socket("127.0.0.1", 2222);
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        
        // Read server version
        String serverVersion = readLine(in);
        System.out.println("Server version: " + serverVersion);
        
        // Send our client version
        out.write(("SSH-2.0-Legoflow-SSH-Client\r\n").getBytes("UTF-8"));
        out.flush();
        
        // Read server KEXINIT
        byte[] serverKexInit = readPacket(in);
        System.out.println("Server KEXINIT length: " + serverKexInit.length);
        System.out.println("Server KEXINIT hex: " + bytesToHex(serverKexInit));
        
        // Parse server KEXINIT
        if (serverKexInit[0] == 20) {
            System.out.println("Server KEXINIT type: 20 (KEXINIT)");
        }
        
        // Build our KEXINIT
        KexInit ourKexInit = KexInit.defaultKexInit();
        byte[] ourKexInitBytes = ourKexInit.encode(false);
        System.out.println("Our KEXINIT length: " + ourKexInitBytes.length);
        System.out.println("Our KEXINIT hex: " + bytesToHex(ourKexInitBytes));
        
        // Send our KEXINIT
        sendPacket(out, ourKexInitBytes);
        System.out.println("Sent our KEXINIT");
        
        // Read server KEXDH_INIT (if any)
        Thread.sleep(500);
        if (in.available() > 0) {
            byte[] serverReply = readPacket(in);
            System.out.println("Server reply length: " + serverReply.length);
            System.out.println("Server reply type: " + (serverReply[0] & 0xFF));
            System.out.println("Server reply hex: " + bytesToHex(serverReply));
        } else {
            System.out.println("No server reply (connection closed?)");
        }
        
        socket.close();
    }
    
    private String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) ch);
        }
        return sb.toString();
    }
    
    private byte[] readPacket(InputStream in) throws IOException {
        byte[] prefix = new byte[4];
        readExact(in, prefix);
        int packetLength = ByteBuffer.wrap(prefix).getInt();
        byte[] paddingLenBytes = new byte[1];
        readExact(in, paddingLenBytes);
        int paddingLength = paddingLenBytes[0] & 0xFF;
        int remainingLength = packetLength - 1;
        byte[] remainingPayload = new byte[remainingLength];
        readExact(in, remainingPayload);
        int payloadLength = remainingLength - paddingLength;
        byte[] message = Arrays.copyOfRange(remainingPayload, 0, payloadLength);
        return message;
    }
    
    private void sendPacket(OutputStream out, byte[] payload) throws IOException {
        byte[] pktLen = ByteBuffer.allocate(4).putInt(payload.length).array();
        out.write(pktLen);
        out.write(payload);
        out.flush();
    }
    
    private void readExact(InputStream in, byte[] buf) throws IOException {
        int offset = 0;
        while (offset < buf.length) {
            int n = in.read(buf, offset, buf.length - offset);
            if (n == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += n;
        }
    }
    
    private static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x ", b & 0xFF));
        return sb.toString().trim();
    }
}
