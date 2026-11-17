import org.apache.sshd.common.cipher.ChaCha20Cipher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public class ChaCha20Debug {
    static final int[] SIGMA = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};

    static int leInt(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    // Print the raw ChaCha20 keystream (no XOR) for a given state
    static byte[] keystream(int[] state) {
        int[] orig = Arrays.copyOf(state, 16);
        for (int round = 0; round < 10; round++) {
            qRound(state, 0, 4, 8, 12); qRound(state, 1, 5, 9, 13);
            qRound(state, 2, 6, 10, 14); qRound(state, 3, 7, 11, 15);
            qRound(state, 0, 5, 10, 15); qRound(state, 1, 6, 11, 12);
            qRound(state, 2, 7, 8, 13); qRound(state, 3, 4, 9, 14);
        }
        byte[] ks = new byte[64];
        for (int i = 0; i < 16; i++)
            ByteBuffer.wrap(ks, i*4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(state[i] - orig[i]);
        return ks;
    }

    static void qRound(int[] s, int a, int b, int c, int d) {
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 16;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 12;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 8;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 7;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 9;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 14;
    }

    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static void printState(String label, int[] st) {
        System.out.println(label);
        for (int i = 0; i < 16; i++)
            System.out.printf("  state[%2d] = 0x%08x%n", i, st[i]);
    }

    public static void main(String[] args) throws Exception {
        byte[] key64 = new byte[64];
        for (int i = 0; i < 64; i++) key64[i] = (byte)(i * 7 + 3);
        byte[] iv8 = new byte[8];
        iv8[7] = 1; // seq=1
        byte[] aad4 = {0, 0, 0, 12};
        byte[] plaintext = "Hello, ChaCha20-Poly1305 test!".getBytes();

        byte[] k2 = Arrays.copyOfRange(key64, 0, 32);
        byte[] k1 = Arrays.copyOfRange(key64, 32, 64);

        // ---- MINA body ----
        ChaCha20Cipher cipher = new ChaCha20Cipher();
        cipher.init(ChaCha20Cipher.Mode.Encrypt, key64, iv8);
        cipher.updateAAD(aad4, 0, 4);
        byte[] buf = new byte[plaintext.length + 16];
        System.arraycopy(plaintext, 0, buf, 0, plaintext.length);
        cipher.update(buf, 0, plaintext.length);
        byte[] minaCt = Arrays.copyOfRange(buf, 0, plaintext.length);
        System.out.println("MINA body ct: " + hex(minaCt));

        // ---- My variant A, counter=1 (what MINA should use) ----
        int[] stA = new int[16];
        System.arraycopy(SIGMA, 0, stA, 0, 4);
        for (int i = 0; i < 8; i++) stA[4+i] = leInt(k2, i*4);
        stA[12] = 1; stA[13] = 0; stA[14] = 0; stA[15] = leInt(iv8, 4);
        printState("My variant A state (counter=1):", stA);
        byte[] ksA = keystream(Arrays.copyOf(stA, 16));
        System.out.println("My keystream[0..16]: " + hex(Arrays.copyOf(ksA, 16)));
        byte[] ctA = new byte[plaintext.length];
        for (int i = 0; i < plaintext.length; i++)
            ctA[i] = (byte)(plaintext[i] ^ ksA[i]);
        System.out.println("My ct (counter=1):  " + hex(ctA));

        // XOR difference
        byte[] diff = new byte[plaintext.length];
        for (int i = 0; i < plaintext.length; i++) diff[i] = (byte)(minaCt[i] ^ ctA[i]);
        System.out.println("XOR diff (MINA^mine): " + hex(diff));
        System.out.println("Match: " + Arrays.equals(minaCt, ctA));

        // Try counter=0
        stA[12] = 0;
        byte[] ksA0 = keystream(Arrays.copyOf(stA, 16));
        byte[] ctA0 = new byte[plaintext.length];
        for (int i = 0; i < plaintext.length; i++)
            ctA0[i] = (byte)(plaintext[i] ^ ksA0[i]);
        System.out.println("\nMy ct (counter=0):  " + hex(ctA0));
        System.out.println("Match counter=0: " + Arrays.equals(minaCt, ctA0));
    }
}
