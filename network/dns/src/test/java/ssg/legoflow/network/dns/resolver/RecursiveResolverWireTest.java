package ssg.legoflow.network.dns.resolver;

import org.junit.jupiter.api.*;
import ssg.legoflow.network.dns.protocol.*;
import ssg.legoflow.network.dns.rdata.ARecord;
import ssg.legoflow.network.dns.rdata.NsRecord;
import ssg.legoflow.network.dns.server.DnsHandler;
import ssg.legoflow.network.dns.server.DnsServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link RecursiveResolver} over real loopback UDP: a self-started
 * {@link DnsServer} with scripted handlers stands in for the root servers
 * (the resolver takes custom root addresses). Referral targets point at
 * TEST-NET-1 (192.0.2.0/24) so the follow-up hop is deterministically
 * unreachable — no external network, no privileged ports.
 */
@Timeout(30)
class RecursiveResolverWireTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private static DnsServer server(DnsHandler handler) throws IOException {
        var s = new DnsServer(new InetSocketAddress("127.0.0.1", 0), handler);
        s.start();
        return s;
    }

    private static DnsMessage query(String name) {
        return DnsMessage.builder()
                .id(0x1234)
                .rd(true)
                .addQuestion(new DnsQuestion(DnsName.of(name), RecordType.A, RecordClass.IN))
                .build();
    }

    private static DnsMessage authResponse(DnsMessage q, String answerIp) {
        return DnsMessage.responseFor(q, ResponseCode.NOERROR)
                .aa(true)
                .ra(true)
                .addAnswer(DnsRecord.of(q.questions().get(0).name(), 300, ARecord.of(answerIp)))
                .build();
    }

    @Test
    void queryWithoutQuestionReturnsFormErr() throws Exception {
        var resolver = new RecursiveResolver(List.of(), TIMEOUT);
        var query = DnsMessage.builder().id(1).build();
        var response = resolver.resolve(query);
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.FORMERR);
    }

    @Test
    void cacheHitReturnsCachedAnswerWithoutNetwork() throws Exception {
        var resolver = new RecursiveResolver(List.of(), TIMEOUT);
        resolver.cache().put(DnsRecord.of("cached.test.example.", 300, ARecord.of("10.9.9.9")));

        var response = resolver.resolve(query("cached.test.example"));
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
        assertThat(response.answers()).hasSize(1);
        assertThat(((ARecord) response.answers().get(0).rdata()).address().getHostAddress())
                .isEqualTo("10.9.9.9");
    }

    @Test
    void authoritativeAnswerOverUdp() throws Exception {
        try (var s = server((q, sender) -> authResponse(q, "192.0.2.99"))) {
            var resolver = new RecursiveResolver(List.of(s.boundAddress()), TIMEOUT);
            var response = resolver.resolve(query("www.test.example"));
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NOERROR);
            assertThat(response.header().qr()).isTrue();
            assertThat(response.header().id()).isEqualTo(0x1234); // rebuilt with the query ID
            assertThat(response.answers()).hasSize(1);
            assertThat(((ARecord) response.answers().get(0).rdata()).address().getHostAddress())
                    .isEqualTo("192.0.2.99");
        }
    }

    @Test
    void nxdomainPropagates() throws Exception {
        try (var s = server((q, sender) ->
                DnsMessage.responseFor(q, ResponseCode.NXDOMAIN).ra(true).build())) {
            var resolver = new RecursiveResolver(List.of(s.boundAddress()), TIMEOUT);
            var response = resolver.resolve(query("missing.test.example"));
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.NXDOMAIN);
            assertThat(response.answers()).isEmpty();
        }
    }

    @Test
    void allServersUnreachableReturnsServfail() throws Exception {
        // bind a server to learn a free port, close it, aim the resolver there
        DnsServer s = server((q, sender) -> authResponse(q, "192.0.2.99"));
        var port = s.boundAddress().getPort();
        s.close();
        var resolver = new RecursiveResolver(List.of(new InetSocketAddress("127.0.0.1", port)),
                Duration.ofSeconds(1));
        var response = resolver.resolve(query("down.test.example"));
        assertThat(response.header().rCode()).isEqualTo(ResponseCode.SERVFAIL);
    }

    @Test
    void referralWithGlueFollowsToUnreachableTargetAndServfails() throws Exception {
        // referral: non-authoritative, no answers, NS in authority,
        // glue A in additional pointing at TEST-NET (unreachable)
        try (var s = server((q, sender) -> DnsMessage.responseFor(q, ResponseCode.NOERROR)
                .ra(true)
                .addAuthority(DnsRecord.of("test.example.", 300, NsRecord.of("ns.test.example.")))
                .addAdditional(DnsRecord.of("ns.test.example.", 300, ARecord.of("192.0.2.1")))
                .build())) {
            var resolver = new RecursiveResolver(List.of(s.boundAddress()), Duration.ofSeconds(1));
            var response = resolver.resolve(query("www.test.example"));
            // the glue hop times out / is refused -> the whole resolution fails
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.SERVFAIL);
        }
    }

    @Test
    void referralNsNameResolvedFromCache() throws Exception {
        // referral WITHOUT glue: the NS name is resolved from the resolver's
        // cache (pre-seeded with an unreachable TEST-NET address)
        try (var s = server((q, sender) -> DnsMessage.responseFor(q, ResponseCode.NOERROR)
                .ra(true)
                .addAuthority(DnsRecord.of("test.example.", 300, NsRecord.of("cached-ns.test.example.")))
                .build())) {
            var resolver = new RecursiveResolver(List.of(s.boundAddress()), Duration.ofSeconds(1));
            resolver.cache().put(DnsRecord.of("cached-ns.test.example.", 300, ARecord.of("192.0.2.77")));
            var response = resolver.resolve(query("www.test.example"));
            assertThat(response.header().rCode()).isEqualTo(ResponseCode.SERVFAIL);
        }
    }

    @Test
    void closeIsIdempotent() throws Exception {
        var resolver = new RecursiveResolver(List.of(), TIMEOUT);
        assertThatCode(() -> {
            resolver.close();
            resolver.close();
        }).doesNotThrowAnyException();
    }
}
