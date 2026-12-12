package ssg.legoflow.network.ldap.codec;

import ssg.legoflow.network.ldap.control.LdapControl;
import ssg.legoflow.network.ldap.filter.SearchFilter;
import ssg.legoflow.network.ldap.protocol.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Full LdapMessage round-trips through {@link LdapCodec} (BER encode to
 * bytes, decode back) for every protocol operation, including the optional
 * component variants that change the encoded form, plus the stateful
 * stream-oriented decode API.
 */
class LdapCodecMessageRoundTripTest {

    private static LdapMessage roundTrip(LdapMessage message) {
        byte[] bytes = LdapCodec.encodeToBytes(message);
        LdapMessage decoded = LdapCodec.decode(bytes);
        assertThat(decoded.messageId()).isEqualTo(message.messageId());
        assertThat(decoded.protocolOp()).isEqualTo(message.protocolOp());
        assertThat(decoded.controls()).isEqualTo(message.controls());
        return decoded;
    }

    private static LdapMessage msg(int id, LdapProtocolOp op) {
        return LdapMessage.of(id, op);
    }

    private static LdapAttribute attr(String type, String value) {
        return new LdapAttribute(type, List.of(value.getBytes(StandardCharsets.UTF_8)));
    }

    // ---- requests ----

    @Test
    void bindSimpleRoundTrip() {
        var op = new BindRequest(3, "cn=alice,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Simple("secret"));
        roundTrip(msg(1, op));
    }

    @Test
    void bindAnonymousNullRoundTrip() {
        var op = new BindRequest(3, "", new BindRequest.AuthenticationChoice.Anonymous());
        roundTrip(msg(2, op));
    }

    @Test
    void bindSaslWithCredentialsRoundTrip() {
        var op = new BindRequest(3, "cn=alice,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Sasl("GSSAPI", "token".getBytes(StandardCharsets.UTF_8)));
        roundTrip(msg(3, op));
    }

    @Test
    void bindSaslWithoutCredentialsRoundTrip() {
        var op = new BindRequest(3, "cn=alice,dc=lego,dc=flow",
                new BindRequest.AuthenticationChoice.Sasl("EXTERNAL", null));
        roundTrip(msg(4, op));
    }

    @Test
    void unbindRoundTrip() {
        roundTrip(msg(5, UnbindRequest.INSTANCE));
    }

    @Test
    void searchRequestRoundTrip() {
        var op = new SearchRequest("dc=lego,dc=flow", SearchScope.WHOLE_SUBTREE,
                DerefAliases.DEREF_ALWAYS, 10, 30, false,
                SearchFilter.and(
                        new SearchFilter.EqualityMatch("objectClass", "person".getBytes(StandardCharsets.UTF_8)),
                        new SearchFilter.Present("mail")),
                List.of("cn", "mail"));
        roundTrip(msg(6, op));
    }

    @Test
    void modifyRequestRoundTrip() {
        var op = new ModifyRequest("cn=bob,dc=lego,dc=flow", List.of(
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.ADD,
                        attr("mail", "bob@example.com")),
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.REPLACE,
                        attr("sn", "robert")),
                new ModifyRequest.Change(ModifyRequest.ModifyOperation.DELETE,
                        new LdapAttribute("oldAttr", List.of()))));
        roundTrip(msg(7, op));
    }

    @Test
    void addRequestRoundTrip() {
        var op = new AddRequest("cn=carol,dc=lego,dc=flow",
                List.of(attr("cn", "carol"), attr("sn", "carol")));
        roundTrip(msg(8, op));
    }

    @Test
    void deleteRequestRoundTrip() {
        roundTrip(msg(9, new DeleteRequest("cn=carol,dc=lego,dc=flow")));
    }

    @Test
    void modifyDnRequestWithNewSuperiorRoundTrip() {
        var op = new ModifyDnRequest("cn=carol,dc=lego,dc=flow", "cn=carolyn", true, "ou=staff,dc=lego,dc=flow");
        roundTrip(msg(10, op));
    }

    @Test
    void modifyDnRequestWithoutNewSuperiorRoundTrip() {
        var op = new ModifyDnRequest("cn=carol,dc=lego,dc=flow", "cn=carolyn", false, null);
        roundTrip(msg(11, op));
    }

    @Test
    void compareRequestRoundTrip() {
        var op = new CompareRequest("cn=carol,dc=lego,dc=flow", "mail",
                "carol@example.com".getBytes(StandardCharsets.UTF_8));
        roundTrip(msg(12, op));
    }

    @Test
    void abandonRequestRoundTrip() {
        roundTrip(msg(13, new AbandonRequest(42)));
    }

    @Test
    void extendedRequestWithValueRoundTrip() {
        var op = new ExtendedRequest(ExtendedRequest.START_TLS_OID,
                "value".getBytes(StandardCharsets.UTF_8));
        roundTrip(msg(14, op));
    }

    @Test
    void extendedRequestWithoutValueRoundTrip() {
        roundTrip(msg(15, new ExtendedRequest(ExtendedRequest.START_TLS_OID, null)));
    }

    // ---- responses ----

    @Test
    void bindResponseWithCredsRoundTrip() {
        var op = new BindResponse(LdapResult.success(),
                "sasl-creds".getBytes(StandardCharsets.UTF_8));
        roundTrip(msg(16, op));
    }

    @Test
    void bindResponseWithoutCredsRoundTrip() {
        roundTrip(msg(17, new BindResponse(LdapResult.success(), null)));
    }

    @Test
    void searchResultEntryRoundTrip() {
        var op = new SearchResultEntry("cn=carol,dc=lego,dc=flow",
                List.of(attr("cn", "carol"), attr("mail", "carol@example.com")));
        roundTrip(msg(18, op));
    }

    @Test
    void searchResultDoneRoundTrip() {
        roundTrip(msg(19, new SearchResultDone(
                LdapResult.of(LdapResultCode.SIZE_LIMIT_EXCEEDED, "size limit"))));
    }

    @Test
    void searchResultReferenceRoundTrip() {
        var op = new SearchResultReference(List.of("ldap://server/dc=other,dc=flow"));
        roundTrip(msg(20, op));
    }

    @Test
    void resultOnlyResponsesRoundTrip() {
        roundTrip(msg(21, new ModifyResponse(LdapResult.success())));
        roundTrip(msg(22, new AddResponse(LdapResult.success())));
        roundTrip(msg(23, new DeleteResponse(LdapResult.success())));
        roundTrip(msg(24, new ModifyDnResponse(LdapResult.success())));
        roundTrip(msg(25, new CompareResponse(LdapResult.success())));
    }

    @Test
    void extendedResponseVariantsRoundTrip() {
        roundTrip(msg(26, new ExtendedResponse(LdapResult.success(),
                "1.3.6.1.4.1.1466.20687", "resp".getBytes(StandardCharsets.UTF_8))));
        roundTrip(msg(27, new ExtendedResponse(LdapResult.success(), null, null)));
    }

    @Test
    void intermediateResponseVariantsRoundTrip() {
        roundTrip(msg(28, new IntermediateResponse("1.3.6.1.1.13.1",
                "state".getBytes(StandardCharsets.UTF_8))));
        roundTrip(msg(29, new IntermediateResponse(null, null)));
    }

    // ---- controls ----

    @Test
    void messageWithControlRoundTrip() {
        var op = new DeleteRequest("cn=carol,dc=lego,dc=flow");
        var message = LdapMessage.of(30, op, List.of(
                new LdapControl("1.2.3.4", true, "ctl".getBytes(StandardCharsets.UTF_8))));
        roundTrip(message);
    }

    // ---- stream-oriented decode ----

    @Test
    void decodeStreamReassemblesPartialBer() {
        var message = msg(31, new DeleteRequest("cn=carol,dc=lego,dc=flow"));
        byte[] bytes = LdapCodec.encodeToBytes(message);
        var codec = new LdapCodec();

        // feed byte by byte: nothing decodes before the final byte, and the
        // accumulator holds the partial data throughout
        int decodedCount = 0;
        for (int i = 0; i < bytes.length; i++) {
            boolean last = i == bytes.length - 1;
            var results = codec.decodeStream(ByteBuffer.wrap(new byte[]{bytes[i]}));
            decodedCount += results.size();
            assertThat(codec.hasBufferedData()).isEqualTo(!last);
        }
        assertThat(decodedCount).isEqualTo(1);
        assertThat(codec.hasBufferedData()).isFalse();
    }

    @Test
    void decodeStreamMultipleMessagesInOneFeed() {
        byte[] first = LdapCodec.encodeToBytes(msg(32, new DeleteRequest("cn=a,dc=x")));
        byte[] second = LdapCodec.encodeToBytes(msg(33, new DeleteRequest("cn=b,dc=x")));
        var all = ByteBuffer.allocate(first.length + second.length);
        all.put(first);
        all.put(second);
        all.flip();
        var results = new LdapCodec().decodeStream(all);
        assertThat(results).hasSize(2);
        assertThat(results.get(0).messageId()).isEqualTo(32);
        assertThat(results.get(1).messageId()).isEqualTo(33);
    }

    @Test
    void decodeStreamEmptyDataReturnsEmptyList() {
        assertThat(new LdapCodec().decodeStream(ByteBuffer.wrap(new byte[0]))).isEmpty();
    }

    @Test
    void tryDecodeReturnsNullOnPartialData() {
        byte[] bytes = LdapCodec.encodeToBytes(msg(34, new DeleteRequest("cn=a,dc=x")));
        assertThat(LdapCodec.tryDecode(ByteBuffer.wrap(bytes, 0, 2))).isNull();
        var decoded = LdapCodec.tryDecode(ByteBuffer.wrap(bytes));
        assertThat(decoded).isNotNull();
        assertThat(decoded.messageId()).isEqualTo(34);
    }
}
