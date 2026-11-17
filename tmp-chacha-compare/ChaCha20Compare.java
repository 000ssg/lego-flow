import org.apache.sshd.common.cipher.ChaCha20Cipher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Empirical ChaCha20-Poly1305 comparison: MINA reference vs. layout/counter variants.
 * Binary comparison only — no spec assumptions.
 */
public class ChaCha20Compare {

    static final int[] SIGMA = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};

    // Variant A: RFC 8439 layout [sigma | key | counter | nonce]
    static byte[] variantA(byte[] key32, byte[] iv8, int counter, byte[] plaintext) {
        int[] state = new int[16];
        System.arraycopy(SIGMA, 0, state, 0, 4);
        for (int i = 0; i < 8; i++)
            state[4+i] = leInt(key32, i*4);
        state[12] = counter; state[13] = 0;
        state[14] = 0;
        state[15] = leInt(iv8, 4); // nonce = LE(seq) at iv[4..8]
        return chachaBlockXor(state, plaintext);
    }

    // Variant B: lego-flow layout [key | sigma | counter | nonce]
    static byte[] variantB(byte[] key32, byte[] iv8, int counter, byte[] plaintext) {
        int[] state = new int[16];
        for (int i = 0; i < 8; i++)
            state[i] = leInt(key32, i*4);
        System.arraycopy(SIGMA, 0, state, 8, 4);
        state[12] = counter; state[13] = 0;
        state[14] = 0;
        state[15] = leInt(iv8, 4);
        return chachaBlockXor(state, plaintext);
    }

    static byte[] chachaBlockXor(int[] state, byte[] plaintext) {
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
        byte[] result = new byte[plaintext.length];
        for (int i = 0; i < plaintext.length; i++)
            result[i] = (byte)(plaintext[i] ^ ks[i]);
        return result;
    }

    static void qRound(int[] s, int a, int b, int c, int d) {
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 16;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 12;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 8;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 7;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 9;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 14;
    }

    static int leInt(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    // MINA: returns [ciphertext | 16-byte tag]; body encrypted with K2
    static byte[] minaBody(byte[] key64, byte[] iv8, byte[] aad4, byte[] plaintext) throws Exception {
        ChaCha20Cipher cipher = new ChaCha20Cipher();
        cipher.init(ChaCha20Cipher.Mode.Encrypt, key64, iv8);
        cipher.updateAAD(aad4, 0, 4);
        byte[] buf = new byte[plaintext.length + 16];
        System.arraycopy(plaintext, 0, buf, 0, plaintext.length);
        cipher.update(buf, 0, plaintext.length);
        return buf;
    }

    // MINA: encrypts the 4-byte AAD (header) in-place, returns [encAad | tag]
    static byte[] minaHeader(byte[] key64, byte[] iv8, byte[] aad4) throws Exception {
        ChaCha20Cipher cipher = new ChaCha20Cipher();
        cipher.init(ChaCha20Cipher.Mode.Encrypt, key64, iv8);
        byte[] buf = new byte[4 + 16];
        System.arraycopy(aad4, 0, buf, 0, 4);
        cipher.updateAAD(buf, 0, 4);
        // no body update; tag not yet finalized — only header XOR is what we need (buf[0..4])
        return buf;
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        byte[] key64 = new byte[64];
        for (int i = 0; i < 64; i++) key64[i] = (byte)(i * 7 + 3);
        byte[] iv8 = new byte[8];
        // MINA requires iv[0..4]==0 ; last 4 bytes = seq (BE)
        iv8[4] = 0; iv8[5] = 0; iv8[6] = 0; iv8[7] = 1; // seq=1 BE
        byte[] aad4 = {0, 0, 0, 12}; // pktLen=12 LE
        byte[] plaintext = "Hello, ChaCha20-Poly1305 test!".getBytes();

        byte[] k2 = Arrays.copyOfRange(key64, 0, 32);   // body key (MINA: first 32)
        byte[] k1 = Arrays.copyOfRange(key64, 32, 64);  // header key (MINA: last 32)

        System.out.println("key64: " + hex(key64));
        System.out.println("iv8:   " + hex(iv8));
        System.out.println("aad4:  " + hex(aad4));
        System.out.println("plain: " + hex(plaintext));
        System.out.println();

        // ---- BODY ----
        byte[] mina = minaBody(key64, iv8, aad4, plaintext);
        byte[] minaCt = Arrays.copyOfRange(mina, 0, plaintext.length);
        byte[] minaTag = Arrays.copyOfRange(mina, plaintext.length, plaintext.length + 16);
        System.out.println("MINA body ct:  " + hex(minaCt));
        System.out.println("MINA tag:      " + hex(minaTag));
        System.out.println();

        for (int counter = 0; counter <= 3; counter++) {
            byte[] a = variantA(k2, iv8, counter, plaintext);
            byte[] b = variantB(k2, iv8, counter, plaintext);
            System.out.printf("body counter=%d: A match=%s  B match=%s%n",
                counter, Arrays.equals(a, minaCt), Arrays.equals(b, minaCt));
        }
        System.out.println();

        // ---- HEADER ----
        byte[] mh = minaHeader(key64, iv8, aad4);
        byte[] minaHeaderCt = Arrays.copyOfRange(mh, 0, 4);
        System.out.println("MINA header ct: " + hex(minaHeaderCt));
        for (int counter = 0; counter <= 3; counter++) {
            byte[] a = variantA(k1, iv8, counter, aad4);
            byte[] b = variantB(k1, iv8, counter, aad4);
            System.out.printf("header counter=%d: A match=%s  B match=%s%n",
                counter, Arrays.equals(a, minaHeaderCt), Arrays.equals(b, minaHeaderCt));
        }
    }
}
