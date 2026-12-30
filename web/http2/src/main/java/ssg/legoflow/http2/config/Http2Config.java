package ssg.legoflow.http2.config;

import ssg.legoflow.http2.connection.Http2Settings;

public class Http2Config {

    private int initialWindowSize = Http2Settings.DEFAULT_INITIAL_WINDOW_SIZE;
    private int maxConcurrentStreams = Http2Settings.DEFAULT_MAX_CONCURRENT_STREAMS;
    private int maxFrameSize = Http2Settings.DEFAULT_MAX_FRAME_SIZE;
    private int maxHeaderListSize = Http2Settings.DEFAULT_MAX_HEADER_LIST_SIZE;
    private boolean enablePush = true;
    private int headerTableSize = Http2Settings.DEFAULT_HEADER_TABLE_SIZE;
    private int port = 8443;
    private String host = "0.0.0.0";
    /** The request's {@code :scheme} pseudo-header. "https" is the RFC
     *  default for h2; h2c (cleartext, no TLS) clients MUST send
     *  "http" (RFC 9113 §8.1.2.3). */
    private String scheme = "https";

    public int initialWindowSize() {
        return initialWindowSize;
    }

    public Http2Config initialWindowSize(int initialWindowSize) {
        this.initialWindowSize = initialWindowSize;
        return this;
    }

    public int maxConcurrentStreams() {
        return maxConcurrentStreams;
    }

    public Http2Config maxConcurrentStreams(int maxConcurrentStreams) {
        this.maxConcurrentStreams = maxConcurrentStreams;
        return this;
    }

    public int maxFrameSize() {
        return maxFrameSize;
    }

    public Http2Config maxFrameSize(int maxFrameSize) {
        if (maxFrameSize < 16384 || maxFrameSize > 16777215) {
            throw new IllegalArgumentException("MAX_FRAME_SIZE must be between 16384 and 16777215");
        }
        this.maxFrameSize = maxFrameSize;
        return this;
    }

    public int maxHeaderListSize() {
        return maxHeaderListSize;
    }

    public Http2Config maxHeaderListSize(int maxHeaderListSize) {
        this.maxHeaderListSize = maxHeaderListSize;
        return this;
    }

    public boolean enablePush() {
        return enablePush;
    }

    public Http2Config enablePush(boolean enablePush) {
        this.enablePush = enablePush;
        return this;
    }

    public int headerTableSize() {
        return headerTableSize;
    }

    public Http2Config headerTableSize(int headerTableSize) {
        this.headerTableSize = headerTableSize;
        return this;
    }

    public int port() {
        return port;
    }

    public Http2Config port(int port) {
        this.port = port;
        return this;
    }

    public String host() {
        return host;
    }

    public Http2Config host(String host) {
        this.host = host;
        return this;
    }

    public String scheme() {
        return scheme;
    }

    public Http2Config scheme(String scheme) {
        this.scheme = scheme;
        return this;
    }

    public static Http2Config defaults() {
        return new Http2Config();
    }

    /** A cleartext (h2c) client config: {@code :scheme} is "http", not
     *  the "https" default. h2c carries no TLS, so the scheme the client
     *  advertises must match the cleartext transport (RFC 9113 §8.1.2.3). */
    public static Http2Config h2c() {
        return new Http2Config().scheme("http");
    }

    public static Http2Config highPerformance() {
        return new Http2Config()
                .initialWindowSize(1048576)
                .maxConcurrentStreams(256)
                .maxFrameSize(65536)
                .maxHeaderListSize(32768);
    }
}
