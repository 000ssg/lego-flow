package ssg.legoflow.http.server;

import ssg.legoflow.blocks.ProcessorStatistics;
import ssg.legoflow.http.core.HttpContext;
import ssg.legoflow.http.core.HttpRequest;
import ssg.legoflow.http.core.HttpResponse;
import ssg.legoflow.service.scope.ApplicationScope;
import ssg.legoflow.service.scope.RequestScope;
import ssg.legoflow.service.scope.SessionScope;
import ssg.legoflow.service.scope.SiteScope;
import ssg.legoflow.service.user.ServiceRole;
import ssg.legoflow.service.user.ServiceUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-contained {@link HttpContext} for request handling outside the
 * DP/DF pipeline — the socket-bound server hosts ({@link HttpServerHost})
 * construct one per connection.
 *
 * <p>Attributes and scopes are no-op holders: a socket exchange has no
 * enclosing service context to bind them to. Handlers that need request
 * state should keep it in the request/response themselves.</p>
 *
 * @since 0.3.0
 */
public final class SimpleHttpContext implements HttpContext {

    private final HttpRequest request;
    private HttpResponse response;

    public SimpleHttpContext(HttpRequest request) {
        this.request = request;
    }

    @Override
    public HttpRequest getRequest() {
        return request;
    }

    @Override
    public HttpResponse getResponse() {
        return response;
    }

    @Override
    public void setResponse(HttpResponse response) {
        this.response = response;
    }

    @Override
    public Logger getLogger() {
        return LoggerFactory.getLogger(SimpleHttpContext.class);
    }

    @Override
    public ProcessorStatistics getStatistics() {
        return new ProcessorStatistics();
    }

    @Override
    public void handleError(Throwable error) {
        getLogger().error("HTTP handling error: {}", error.getMessage(), error);
    }

    @Override
    public <T> T getAttribute(String key) {
        return null;
    }

    @Override
    public void setAttribute(String key, Object value) {
        // no enclosing service context to hold attributes in
    }

    @Override
    public SiteScope getSiteScope() {
        return null;
    }

    @Override
    public ApplicationScope getApplicationScope() {
        return null;
    }

    @Override
    public SessionScope getSessionScope() {
        return null;
    }

    @Override
    public RequestScope getRequestScope() {
        return null;
    }

    @Override
    public ServiceUser getUser() {
        return ServiceUser.anonymous();
    }

    @Override
    public boolean hasRole(ServiceRole role) {
        return false;
    }

    @Override
    public void checkPermission(String operation) {
        // no permission system bound to a socket exchange
    }
}
