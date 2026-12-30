package ssg.legoflow.http.config;

import ssg.legoflow.http.feature.HttpFeatureSet;
import ssg.legoflow.http.security.SslConfig;
import java.time.Duration;

public class ClientConfig extends HttpConfig {

    /** Default TCP connect budget for the wire transport. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /**
     * Default read budget for the wire transport — the 30 s E2E scale:
     * the exchange (first byte, body, EOF wait) must outlast a stalled
     * peer, and the client-side detector must outlast the server's
     * legitimate worst case.
     */
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

    private SslConfig sslConfig;
    private boolean followRedirects = true;
    private int maxRedirects = 5;
    private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
    private Duration readTimeout = DEFAULT_READ_TIMEOUT;

    public ClientConfig(HttpFeatureSet featureSet) {
        super(featureSet);
    }

    public SslConfig getSslConfig() { return sslConfig; }
    public void setSslConfig(SslConfig sslConfig) { this.sslConfig = sslConfig; }
    public boolean isFollowRedirects() { return followRedirects; }
    public void setFollowRedirects(boolean followRedirects) { this.followRedirects = followRedirects; }
    public int getMaxRedirects() { return maxRedirects; }
    public void setMaxRedirects(int maxRedirects) { this.maxRedirects = maxRedirects; }
    public Duration getConnectTimeout() { return connectTimeout; }
    public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
    public Duration getReadTimeout() { return readTimeout; }
    public void setReadTimeout(Duration readTimeout) { this.readTimeout = readTimeout; }
}
