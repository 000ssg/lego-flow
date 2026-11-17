package ssg.legoflow.ssh;

import org.junit.jupiter.api.Test;
import ssg.legoflow.ssh.kex.KexInit;

import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compare exact KEXINIT bytes between OpenSSH and our implementation.
 */
public class SshKexInitExactComparisonTest {

    @Test
    public void testCompareKexInitBytes() throws Exception {
        // Skip - requires manual OpenSSH server setup for wire comparison
        org.junit.jupiter.api.Assumptions.assumeTrue(false, "Skipping - requires manual OpenSSH server setup");
    }
}
