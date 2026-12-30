package ssg.legoflow.http.proxy;

import ssg.legoflow.http.core.*;
import ssg.legoflow.http.proxy.forward.ForwardProxy;
import ssg.legoflow.http.proxy.forward.ForwardProxyConfig;
import ssg.legoflow.http.proxy.reverse.BackendServer;
import ssg.legoflow.http.proxy.reverse.ProxyRoute;
import ssg.legoflow.http.proxy.reverse.ReverseProxy;
import ssg.legoflow.http.proxy.reverse.ReverseProxyConfig;
import ssg.legoflow.http.server.HttpServerHost;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
class ProxyHandlerTest {

    @Test
    void testForwardProxyHandler() {
        var fp = new ForwardProxy(new ForwardProxyConfig()) {
            @Override
            protected HttpResponse performUpstreamRequest(HttpRequest request, TargetAddress target) {
                return HttpResponse.of(HttpStatus.OK, "forwarded");
            }
        };
        var handler = ProxyHandler.forForwardProxy(fp);

        var request = HttpRequest.of(HttpMethod.GET, "http://example.com/page");
        var response = handler.handle(null, request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void testReverseProxyHandler() throws Exception {
        // Real backend leg — a live lego responder, not a canned forwarder
        var host = new HttpServerHost("127.0.0.1", 0,
                (ctx, request) -> HttpResponse.of(HttpStatus.OK, "proxied " + request.getUri()));
        host.start();
        try {
            var rp = new ReverseProxy(new ReverseProxyConfig());
            rp.addRoute(ProxyRoute.of("/", new BackendServer("127.0.0.1", host.getPort())));

            var handler = ProxyHandler.forReverseProxy(rp);
            var request = HttpRequest.of(HttpMethod.GET, "/page");
            var response = handler.handle(null, request);
            assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBodyAsString()).isEqualTo("proxied /page");
        } finally {
            host.close();
        }
    }

    @Test
    void testGetForwardProxy() {
        var fp = new ForwardProxy(new ForwardProxyConfig());
        var handler = ProxyHandler.forForwardProxy(fp);
        assertThat(handler.getForwardProxy()).isSameAs(fp);
        assertThat(handler.getReverseProxy()).isNull();
    }

    @Test
    void testGetReverseProxy() {
        var rp = new ReverseProxy(new ReverseProxyConfig());
        var handler = ProxyHandler.forReverseProxy(rp);
        assertThat(handler.getReverseProxy()).isSameAs(rp);
        assertThat(handler.getForwardProxy()).isNull();
    }

    @Test
    void testForwardProxyHandlerError() {
        var fp = new ForwardProxy(new ForwardProxyConfig()) {
            @Override
            public HttpResponse handleRequest(HttpRequest request) {
                throw new RuntimeException("simulated error");
            }
        };
        var handler = ProxyHandler.forForwardProxy(fp);
        var response = handler.handle(null, HttpRequest.of(HttpMethod.GET, "http://example.com/"));
        assertThat(response.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void testForwardProxyHandlerConnectMethod() {
        var fp = new ForwardProxy(new ForwardProxyConfig()) {
            @Override
            protected HttpResponse performUpstreamRequest(HttpRequest request, TargetAddress target) {
                return HttpResponse.of(HttpStatus.OK);
            }
        };
        var handler = ProxyHandler.forForwardProxy(fp);
        var response = handler.handle(null, HttpRequest.of(HttpMethod.CONNECT, "example.com:443"));
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void testReverseProxyHandlerNotFound() {
        var rp = new ReverseProxy(new ReverseProxyConfig());
        // No routes added
        var handler = ProxyHandler.forReverseProxy(rp);
        var response = handler.handle(null, HttpRequest.of(HttpMethod.GET, "/no-route"));
        assertThat(response.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void testHandlerWithNullContext() {
        var fp = new ForwardProxy(new ForwardProxyConfig()) {
            @Override
            protected HttpResponse performUpstreamRequest(HttpRequest request, TargetAddress target) {
                return HttpResponse.of(HttpStatus.OK, "works");
            }
        };
        var handler = ProxyHandler.forForwardProxy(fp);
        // null context should be fine
        var response = handler.handle(null, HttpRequest.of(HttpMethod.GET, "http://example.com/"));
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK);
    }
}
