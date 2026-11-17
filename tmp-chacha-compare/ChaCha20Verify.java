import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

// Verify ChaCha20 core against RFC 8439 test vector
public class ChaCha20Verify {
    static final int[] SIGMA = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};

    static void qRound(int[] s, int a, int b, int c, int d) {
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 16;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 12;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 8;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 7;
        s[a] += s[b]; s[d] ^= s[a]; s[d] >>>= 9;
        s[c] += s[d]; s[b] ^= s[c]; s[b] >>>= 14;
    }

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

    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static void main(String[] args) {
        // RFC 8439 A.1: key = 00:01:02:...:1f, nonce=00:00:00:00:00:00:00:4a:00:00:00, counter=1
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) i;
        int[] state = new int[16];
        System.arraycopy(SIGMA, 0, state, 0, 4);
        for (int i = 0; i < 8; i++)
            state[4+i] = ByteBuffer.wrap(key, i*4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        state[12] = 1; // counter
        state[13] = 0;            // nonce bytes 0-3 (LE)
        state[14] = 0x4a000000;   // nonce bytes 4-7 (LE: byte7=4a is MSB)
        state[15] = 0;            // nonce bytes 8-11

        byte[] ks = keystream(Arrays.copyOf(state, 16));
        String mine = hex(ks);
        String expected = "8843d7f92a30b50a4186741da2f5565932ca956d91f2930c717c5ede2142147142b69e85783101c06b807ab896d34d8f";
        System.out.println("Mine:     " + mine);
        System.out.println("Expected: " + expected);
        System.out.println("Match: " + mine.equals(expected));
    }
}
