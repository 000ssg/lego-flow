package ssg.legoflow.http3.quic;

/**
 * Golden vectors of RFC 8448 Section 3 (Simple 1-RTT Handshake:
 * no PSK, x25519, server-authenticated with an RSA-PSS key) —
 * extracted programmatically from the pinned spec text
 * ({@code web/http3/doc/specs/rfc8448.txt}) and verified
 * end-to-end against the RFC 8446 §7.1 key schedule before use
 * (Protocol Fix Discipline: pinned by the spec's printed values,
 * not by round-trips). Spec line references: early 212, derived
 * 247, handshake 262, c/s hs traffic 273/297, master 312/327,
 * finished key 423, server Finished 436, c/s ap traffic 532/547,
 * exp master 570, client Finished 666, res master 720, resumption
 * secret 747.
 */
public final class QuicTls13Golden {

    private QuicTls13Golden() {
    }

    /** early_secret = HKDF-Extract(0, 0) (spec line 212). */
    public static final byte[] EARLY_SECRET = concat(
                "33ad0a1c607ec03b",
                "09e6cd9893680ce2",
                "10adf300aa1f2660",
                "e1b22e10f170f92a"
            );

    /** Transcript-Hash of zero messages = Hash(EMPTY). */
    public static final byte[] TRANSCRIPT_HASH0 = concat(
                "e3b0c44298fc1c14",
                "9afbf4c8996fb924",
                "27ae41e4649b934c",
                "a495991b7852b855"
            );

    /** derived_secret, context Hash(EMPTY) (line 247). */
    public static final byte[] DERIVED_SECRET = concat(
                "6f2615a108c702c5",
                "678f54fc9dbab697",
                "16c076189c48250c",
                "ebeac3576c3611ba"
            );

    /** the x25519 shared secret of the trace key pair (line 271). */
    public static final byte[] DHE_SHARED = concat(
                "8bd4054fb55b9d63",
                "fdfbacf9f04b9f0d",
                "35e6d63f537563ef",
                "d46272900f89492d"
            );

    /** handshake_secret = HKDF-Extract(derived, DHE) (line 262). */
    public static final byte[] HANDSHAKE_SECRET = concat(
                "1dc826e93606aa6f",
                "dc0aadc12f741b01",
                "046aa6b99f691ed2",
                "21a9f0ca043fbeac"
            );

    /** Transcript-Hash(ClientHello, ServerHello) (line 292). */
    public static final byte[] TRANSCRIPT_AFTER_HELLOS = concat(
                "860c06edc07858ee",
                "8e78f0e7428c58ed",
                "d6b43f2ca3e6e95f",
                "02ed063cf0e1cad8"
            );

    /** client_handshake_traffic_secret (line 273). */
    public static final byte[] CLIENT_HS_TRAFFIC = concat(
                "b3eddb126e067f35",
                "a780b3abf45e2d8f",
                "3b1a950738f52e96",
                "00746a0e27a55a21"
            );

    /** server_handshake_traffic_secret (line 297). */
    public static final byte[] SERVER_HS_TRAFFIC = concat(
                "b67b7d690cc16c4e",
                "75e54213cb2d37b4",
                "e9c912bcded9105d",
                "42befd59d391ad38"
            );

    /** inner value of the master step: Derive-Secret(handshake_secret, derived, EMPTY) (line 312). */
    public static final byte[] MASTER_DERIVED = concat(
                "43de77e0c7771385",
                "9a944db9db2590b5",
                "3190a65b3ee2e4f1",
                "2dd7a0bb7ce254b4"
            );

    /** master_secret = HKDF-Extract(master derived, 0) (line 327). */
    public static final byte[] MASTER_SECRET = concat(
                "18df06843d13a08b",
                "f2a449844c5f8a47",
                "8001bc4d4c627984",
                "d5a41da8d0402919"
            );

    /** the server's finished key; BaseKey = server handshake traffic secret (line 423). */
    public static final byte[] SERVER_FINISHED_KEY = concat(
                "008d3b66f816ea55",
                "9f96b537e885c31f",
                "c068bf492c652f01",
                "f288a1d8cdc19fc8"
            );

    /** the server's Finished verify_data (line 436). */
    public static final byte[] SERVER_FINISHED_VERIFY = concat(
                "9b9b141d906337fb",
                "d2cbdce71df4deda",
                "4ab42c309572cb7f",
                "ffee5454b78f0718"
            );

    /** client_application_traffic_secret_0 (line 532). */
    public static final byte[] CLIENT_AP_TRAFFIC = concat(
                "9e40646ce79a7f9d",
                "c05af8889bce6552",
                "875afa0b06df0087",
                "f792ebb7c17504a5"
            );

    /** server_application_traffic_secret_0 (line 547). */
    public static final byte[] SERVER_AP_TRAFFIC = concat(
                "a11af9f05531f856",
                "ad47116b45a95032",
                "8204b4f44bfb6b3a",
                "4b4f1f3fcb631643"
            );

    /** exporter_master_secret (line 570). */
    public static final byte[] EXPORTER_MASTER = concat(
                "fe22f881176eda18",
                "eb8f44529e6792c5",
                "0c9a3f89452f68d8",
                "ae311b4309d3cf50"
            );

    /** the client's Finished verify_data (line 687). */
    public static final byte[] CLIENT_FINISHED_VERIFY = concat(
                "a8ec436d677634ae",
                "525ac1fcebe11a03",
                "9ec17694fac6e985",
                "27b642f2edd5ce61"
            );

    /** resumption_master_secret, context through client Finished (line 720). */
    public static final byte[] RESUMPTION_MASTER = concat(
                "7df235f2031d2a05",
                "1287d02b0241b0bf",
                "daf86cc856231f2d",
                "5aba46c434ec196c"
            );

    /** the generated resumption secret (line 747 step). */
    public static final byte[] RESUMPTION_SECRET = concat(
                "4ecd0eb6ec3b4d87",
                "f5d6028f922ca4c5",
                "851a277fd41311c9",
                "e62d2c9492e1c4f3"
            );

    /** the trace client's x25519 private key (line 164). */
    public static final byte[] X25519_CLIENT_PRIVATE = concat(
                "49af42ba7f799485",
                "2d713ef2784bcbca",
                "a7911de26adc5642",
                "cb634540e7ea5005"
            );

    /** the trace client's x25519 public key (line 167). */
    public static final byte[] X25519_CLIENT_PUBLIC = concat(
                "99381de560e4bd43",
                "d23d8e435a7dbafe",
                "b3c06e51c13cae4d",
                "5413691e529aaf2c"
            );

    /** the trace server's x25519 private key (line 237). */
    public static final byte[] X25519_SERVER_PRIVATE = concat(
                "b1580eeadf6dd589",
                "b8ef4f2d5652578c",
                "c810e9980191ec8d",
                "058308cea216a21e"
            );

    /** the trace server's x25519 public key (line 240). */
    public static final byte[] X25519_SERVER_PUBLIC = concat(
                "c9828876112095fe",
                "66762bdbf7c672e1",
                "56d6cc253b833df1",
                "dd69b1b04e751f0f"
            );

    /** the trace ClientHello, 196 octets (line 177). */
    public static final byte[] CLIENT_HELLO_WIRE = concat(
                "010000c00303cb34",
                "ecb1e78163ba1c38",
                "c6dacb196a6dffa2",
                "1a8d9912ec18a2ef",
                "6283024dece70000",
                "0613011303130201",
                "0000910000000b00",
                "0900000673657276",
                "6572ff0100010000",
                "0a00140012001d00",
                "1700180019010001",
                "0101020103010400",
                "2300000033002600",
                "24001d002099381d",
                "e560e4bd43d23d8e",
                "435a7dbafeb3c06e",
                "51c13cae4d541369",
                "1e529aaf2c002b00",
                "03020304000d0020",
                "001e040305030603",
                "0203080408050806",
                "0401050106010201",
                "0402050206020202",
                "002d00020101001c",
                "00024001"
            );

    /** the trace ServerHello, 90 octets (line 245). */
    public static final byte[] SERVER_HELLO_WIRE = concat(
                "020000560303a6af",
                "06a4121860dc5e6e",
                "60249cd34c95930c",
                "8ac5cb1434dac155",
                "772ed3e269280013",
                "0100002e00330024",
                "001d0020c9828876",
                "112095fe66762bdb",
                "f7c672e156d6cc25",
                "3b833df1dd69b1b0",
                "4e751f0f002b0002",
                "0304"
            );

    /** the trace EncryptedExtensions, 40 octets (line 382). */
    public static final byte[] ENCRYPTED_EXTENSIONS_WIRE = concat(
                "080000240022000a",
                "00140012001d0017",
                "0018001901000101",
                "010201030104001c",
                "0002400100000000"
            );

    /**
     * The trace Certificate message, 445 octets. The spec prints the
     * same certificate in several traces; the Section 3 print (line
     * 388 of doc/specs/rfc8448.txt) carries a one-byte shift in the
     * certificate body (invalid ASN.1) — this constant is the valid
     * print, whose self-signature (sha256WithRSAEncryption, CN=rsa,
     * 1024-bit) verifies against its own public key.
     */
    public static final byte[] CERTIFICATE_WIRE = concat(
                "0b0001b9000001b5",
                "0001b0308201ac30",
                "820115a003020102",
                "020102300d06092a",
                "864886f70d01010b",
                "0500300e310c300a",
                "0603550403130372",
                "7361301e170d3136",
                "3037333030313233",
                "35395a170d323630",
                "3733303031323335",
                "395a300e310c300a",
                "0603550403130372",
                "736130819f300d06",
                "092a864886f70d01",
                "0101050003818d00",
                "30818902818100b4",
                "bb498f8279303d98",
                "0836399b36c6988c",
                "0c68de55e1bdb826",
                "d3901a2461eafd2d",
                "e49a91d015abbc9a",
                "95137ace6c1af19e",
                "aa6af98c7ced4312",
                "0998e187a80ee0cc",
                "b0524b1b018c3e0b",
                "63264d449a6d38e2",
                "2a5fda4308467480",
                "30530ef0461c8ca9",
                "d9efbfae8ea6d1d0",
                "3e2bd193eff0ab9a",
                "8002c47428a6d35a",
                "8d88d79f7f1e3f02",
                "03010001a31a3018",
                "30090603551d1304",
                "023000300b060355",
                "1d0f0404030205a0",
                "300d06092a864886",
                "f70d01010b050003",
                "81810085aad2a0e5",
                "b9276b908c65f73a",
                "7267170618a54c5f",
                "8a7b337d2df7a594",
                "365417f2eae8f8a5",
                "8c8f8172f9319cf3",
                "6b7fd6c55b80f21a",
                "03015156726096fd",
                "335e5e67f2dbf102",
                "702e608ccae6bec1",
                "fc63a42a99be5c3e",
                "b7107c3c54e9b9eb",
                "2bd5203b1c3b84e0",
                "a8b2f759409ba3ea",
                "c9d91d402dcc0cc8",
                "f8961229ac9187b4",
                "2b4de10000"
            );

    /** the trace CertificateVerify, 136 octets (line 422). */
    public static final byte[] CERTIFICATE_VERIFY_WIRE = concat(
                "0f00008408040080",
                "5a747c5d88fa9bd2",
                "e55ab085a61015b7",
                "211f824cd484145a",
                "b3ff52f1fda8477b",
                "0b7abc90db78e2d3",
                "3a5c141a078653fa",
                "6bef780c5ea248ee",
                "aaa785c4f394cab6",
                "d30bbe8d4859ee51",
                "1f602957b15411ac",
                "027671459e46445c",
                "9ea58c181e818e95",
                "b8c3fb0bf3278409",
                "d3be152a3da5043e",
                "063dda65cdf5aea2",
                "0d53dfacd42f74f3"
            );

    /** the trace server Finished, 36 octets (line 448). */
    public static final byte[] SERVER_FINISHED_WIRE = concat(
                "140000209b9b141d",
                "906337fbd2cbdce7",
                "1df4deda4ab42c30",
                "9572cb7fffee5454",
                "b78f0718"
            );

    /** the trace client Finished, 36 octets (line 704). */
    public static final byte[] CLIENT_FINISHED_WIRE = concat(
                "14000020a8ec436d",
                "677634ae525ac1fc",
                "ebe11a039ec17694",
                "fac6e98527b642f2",
                "edd5ce61"
            );

    private static byte[] concat(String... parts) {
        int len = 0;
        for (String p : parts) {
            len += p.length() / 2;
        }
        byte[] out = new byte[len];
        int o = 0;
        for (String p : parts) {
            for (int i = 0; i < p.length(); i += 2) {
                out[o++] = (byte) Integer.parseInt(p.substring(i, i + 2), 16);
            }
        }
        return out;
    }
}
