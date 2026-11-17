package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Compare our KEXINIT with a working OpenSSH client.
 */
public class SshOpenSshKexInitComparisonTest {

    @Test
    public void compareKexInitFormats() {
        // Our client's KEXINIT
        KexInit ourKex = new KexInit(
            new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16},
            List.of("ecdh-sha2-nistp256", "curve25519-sha256", "diffie-hellman-group14-sha256", "kex-strict-c-v00@openssh.com"),
            List.of("ssh-ed25519"),
            List.of("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com", "aes256-gcm@openssh.com", "aes256-ctr"),
            List.of("aes128-gcm@openssh.com", "chacha20-poly1305@openssh.com", "aes256-gcm@openssh.com", "aes256-ctr"),
            List.of("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            List.of("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256"),
            List.of("none"),
            List.of("none"),
            List.of(),
            List.of(),
            false  // firstKexPacketFollows = false
        );

        byte[] ourBytes = ourKex.encode();
        System.err.println("=== OUR KEXINIT ===");
        System.err.println("Length: " + ourBytes.length);
        System.err.println("First 50 bytes: " + java.util.Arrays.toString(java.util.Arrays.copyOf(ourBytes, 50)));
        System.err.println("firstKexPacketFollows: " + ourKex.firstKexPacketFollows());
        System.err.println();

        // Working OpenSSH 10.3 client KEXINIT (simulated)
        KexInit openSshKex = new KexInit(
            new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16},
            List.of("curve25519-sha256", "curve25519-sha256@libssh.org", "ecdh-sha2-nistp256", "ecdh-sha2-nistp384", "ecdh-sha2-nistp521", "diffie-hellman-group-exchange-sha256", "diffie-hellman-group16-sha512", "diffie-hellman-group18-sha512", "diffie-hellman-group14-sha256", "kex-strict-c-v00@openssh.com"),
            List.of("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256", "ssh-dss"),
            List.of("chacha20-poly1305@openssh.com", "aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "aes128-ctr", "aes192-ctr", "aes256-ctr"),
            List.of("chacha20-poly1305@openssh.com", "aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "aes128-ctr", "aes192-ctr", "aes256-ctr"),
            List.of("hmac-etm@openssh.com", "hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com", "umac-128-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512", "umac-128@openssh.com"),
            List.of("hmac-etm@openssh.com", "hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com", "umac-128-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512", "umac-128@openssh.com"),
            List.of("none", "zlib@openssh.com"),
            List.of("none", "zlib@openssh.com"),
            List.of(),
            List.of(),
            true  // firstKexPacketFollows = true (OpenSSH client sends this)
        );

        byte[] openSshBytes = openSshKex.encode();
        System.err.println("=== OPENSSH KEXINIT (simulated) ===");
        System.err.println("Length: " + openSshBytes.length);
        System.err.println("First 50 bytes: " + java.util.Arrays.toString(java.util.Arrays.copyOf(openSshBytes, 50)));
        System.err.println("firstKexPacketFollows: " + openSshKex.firstKexPacketFollows());
        System.err.println();

        // Compare key differences
        System.err.println("=== COMPARISON ===");
        System.err.println("Our kexAlgorithms count: " + ourKex.kexAlgorithms().size());
        System.err.println("OpenSSH kexAlgorithms count: " + openSshKex.kexAlgorithms().size());
        System.err.println("Our firstKexPacketFollows: " + ourKex.firstKexPacketFollows());
        System.err.println("OpenSSH firstKexPacketFollows: " + openSshKex.firstKexPacketFollows());
    }
}
