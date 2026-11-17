import org.apache.sshd.common.cipher.ChaCha20Cipher;
import java.util.Arrays;

/**
 * Generate MINA reference ciphertext for seq=0 and seq=1 so the nonce
 * (derived from seq) is distinguishable in the comparison.
 */
public class MinaRef {
    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static byte[] encryptBody(byte[] key64, byte[] iv8, byte[] aad4, byte[] plaintext) throws Exception {
        ChaCha20Cipher cipher = new ChaCha20Cipher();
        cipher.init(ChaCha20Cipher.Mode.Encrypt, key64, iv8);
        cipher.updateAAD(aad4, 0, 4);
        byte[] buf = new byte[plaintext.length + 16];
        System.arraycopy(plaintext, 0, buf, 0, plaintext.length);
        cipher.update(buf, 0, plaintext.length);
        return buf; // [ct | tag]
    }

    public static void main(String[] args) throws Exception {
        byte[] key64 = new byte[64];
        for (int i = 0; i < 64; i++) key64[i] = (byte)(i * 7 + 3);
        byte[] aad4 = {0, 0, 0, 12};
        byte[] plaintext = "Hello, ChaCha20-Poly1305 test!".getBytes();

        for (int seq = 0; seq <= 1; seq++) {
            byte[] iv8 = new byte[8];
            iv8[7] = (byte) seq; // seq in BE at bytes[4..8]

            byte[] out = encryptBody(key64, iv8, aad4, plaintext);
            byte[] ct = Arrays.copyOfRange(out, 0, plaintext.length);
            byte[] tag = Arrays.copyOfRange(out, plaintext.length, plaintext.length + 16);
            System.out.println("seq=" + seq);
            System.out.println("  iv8:   " + hex(iv8));
            System.out.println("  ct:    " + hex(ct));
            System.out.println("  tag:   " + hex(tag));
        }
    }
}
