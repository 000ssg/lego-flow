package ssg.legoflow.http3.qpack;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class QpackStaticTableTest {

    @Test
    void testStaticTableSize() {
        // Given/When
        var size = QpackStaticTable.getSize();

        // Then: 99 entries per RFC 9204 Appendix A
        assertThat(size).isEqualTo(99);
    }

    @Test
    void testFirstEntry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(0);

        // Then
        assertThat(entry.name()).isEqualTo(":authority");
        assertThat(entry.value()).isEmpty();
    }

    @Test
    void testPathEntry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(1);

        // Then
        assertThat(entry.name()).isEqualTo(":path");
        assertThat(entry.value()).isEqualTo("/");
    }

    @Test
    void testMethodGetEntry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(17);

        // Then
        assertThat(entry.name()).isEqualTo(":method");
        assertThat(entry.value()).isEqualTo("GET");
    }

    @Test
    void testMethodPostEntry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(20);

        // Then
        assertThat(entry.name()).isEqualTo(":method");
        assertThat(entry.value()).isEqualTo("POST");
    }

    @Test
    void testStatus200Entry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(25);

        // Then
        assertThat(entry.name()).isEqualTo(":status");
        assertThat(entry.value()).isEqualTo("200");
    }

    @Test
    void testSchemeHttps() {
        // Given/When
        var entry = QpackStaticTable.getEntry(23);

        // Then
        assertThat(entry.name()).isEqualTo(":scheme");
        assertThat(entry.value()).isEqualTo("https");
    }

    @Test
    void testContentTypeJson() {
        // Given/When
        var entry = QpackStaticTable.getEntry(46);

        // Then
        assertThat(entry.name()).isEqualTo("content-type");
        assertThat(entry.value()).isEqualTo("application/json");
    }

    @Test
    void testLastEntry() {
        // Given/When
        var entry = QpackStaticTable.getEntry(98);

        // Then
        assertThat(entry.name()).isEqualTo("x-frame-options");
        assertThat(entry.value()).isEqualTo("sameorigin");
    }

    /**
     * Golden pin of the COMPLETE static table against RFC 9204 Appendix A
     * (Table 4, as pinned in doc/specs/rfc9204.txt). Every index is asserted
     * — the 2026-12-28 interop audit found indices 55-98 had silently drifted
     * to a draft-era table, which corrupted every header at a divergent index
     * in BOTH directions (e.g. aioquic encodes :status 100 as index 63; a
     * decoder with the draft-era table reads a different field entirely).
     */
    @Test
    void testFullTableMatchesRfc9204AppendixA() {
        String[][] expected = {
            {":authority", ""}, {":path", "/"}, {"age", "0"},
            {"content-disposition", ""}, {"content-length", "0"}, {"cookie", ""},
            {"date", ""}, {"etag", ""}, {"if-modified-since", ""},
            {"if-none-match", ""}, {"last-modified", ""}, {"link", ""},
            {"location", ""}, {"referer", ""}, {"set-cookie", ""},
            {":method", "CONNECT"}, {":method", "DELETE"}, {":method", "GET"},
            {":method", "HEAD"}, {":method", "OPTIONS"}, {":method", "POST"},
            {":method", "PUT"}, {":scheme", "http"}, {":scheme", "https"},
            {":status", "103"}, {":status", "200"}, {":status", "304"},
            {":status", "404"}, {":status", "503"}, {"accept", "*/*"},
            {"accept", "application/dns-message"},
            {"accept-encoding", "gzip, deflate, br"}, {"accept-ranges", "bytes"},
            {"access-control-allow-headers", "cache-control"},
            {"access-control-allow-headers", "content-type"},
            {"access-control-allow-origin", "*"}, {"cache-control", "max-age=0"},
            {"cache-control", "max-age=2592000"}, {"cache-control", "max-age=604800"},
            {"cache-control", "no-cache"}, {"cache-control", "no-store"},
            {"cache-control", "public, max-age=31536000"},
            {"content-encoding", "br"}, {"content-encoding", "gzip"},
            {"content-type", "application/dns-message"},
            {"content-type", "application/javascript"},
            {"content-type", "application/json"},
            {"content-type", "application/x-www-form-urlencoded"},
            {"content-type", "image/gif"}, {"content-type", "image/jpeg"},
            {"content-type", "image/png"}, {"content-type", "text/css"},
            {"content-type", "text/html;charset=utf-8"},
            {"content-type", "text/plain"},
            {"content-type", "text/plain;charset=utf-8"},
            {"range", "bytes=0-"},
            {"strict-transport-security", "max-age=31536000"},
            {"strict-transport-security", "max-age=31536000;includesubdomains"},
            {"strict-transport-security", "max-age=31536000;includesubdomains;preload"},
            {"vary", "accept-encoding"}, {"vary", "origin"},
            {"x-content-type-options", "nosniff"},
            {"x-xss-protection", "1; mode=block"},
            {":status", "100"}, {":status", "204"}, {":status", "206"},
            {":status", "302"}, {":status", "400"}, {":status", "403"},
            {":status", "421"}, {":status", "425"}, {":status", "500"},
            {"accept-language", ""},
            {"access-control-allow-credentials", "FALSE"},
            {"access-control-allow-credentials", "TRUE"},
            {"access-control-allow-headers", "*"},
            {"access-control-allow-methods", "get"},
            {"access-control-allow-methods", "get, post, options"},
            {"access-control-allow-methods", "options"},
            {"access-control-expose-headers", "content-length"},
            {"access-control-request-headers", "content-type"},
            {"access-control-request-method", "get"},
            {"access-control-request-method", "post"},
            {"alt-svc", "clear"}, {"authorization", ""},
            {"content-security-policy", "script-src 'none';object-src 'none';base-uri 'none'"},
            {"early-data", "1"}, {"expect-ct", ""}, {"forwarded", ""},
            {"if-range", ""}, {"origin", ""}, {"purpose", "prefetch"},
            {"server", ""}, {"timing-allow-origin", "*"},
            {"upgrade-insecure-requests", "1"}, {"user-agent", ""},
            {"x-forwarded-for", ""}, {"x-frame-options", "deny"},
            {"x-frame-options", "sameorigin"},
        };
        assertThat(QpackStaticTable.getSize()).isEqualTo(expected.length);
        for (int i = 0; i < expected.length; i++) {
            var entry = QpackStaticTable.getEntry(i);
            assertThat(entry.name()).as("entry %d name", i).isEqualTo(expected[i][0]);
            assertThat(entry.value()).as("entry %d value", i).isEqualTo(expected[i][1]);
        }
    }

    @Test
    void testFindEntryHighIndices() {
        // The indices that diverged in the draft-era table (>= 55)
        assertThat(QpackStaticTable.findEntry("x-frame-options", "deny")).isEqualTo(97);
        assertThat(QpackStaticTable.findEntry(":status", "100")).isEqualTo(63);
        assertThat(QpackStaticTable.findEntry("strict-transport-security", "max-age=31536000")).isEqualTo(56);
        assertThat(QpackStaticTable.findEntry("vary", "origin")).isEqualTo(60);
    }

    @Test
    void testFindEntryExact() {
        // Given/When/Then
        assertThat(QpackStaticTable.findEntry(":method", "GET")).isEqualTo(17);
        assertThat(QpackStaticTable.findEntry(":method", "POST")).isEqualTo(20);
        assertThat(QpackStaticTable.findEntry(":path", "/")).isEqualTo(1);
        assertThat(QpackStaticTable.findEntry(":status", "200")).isEqualTo(25);
        assertThat(QpackStaticTable.findEntry(":scheme", "https")).isEqualTo(23);
    }

    @Test
    void testFindEntryNotFound() {
        // Given/When/Then
        assertThat(QpackStaticTable.findEntry(":method", "TRACE")).isEqualTo(-1);
        assertThat(QpackStaticTable.findEntry("x-custom", "value")).isEqualTo(-1);
    }

    @Test
    void testFindNameIndex() {
        // Given/When/Then
        assertThat(QpackStaticTable.findNameIndex(":authority")).isEqualTo(0);
        assertThat(QpackStaticTable.findNameIndex(":method")).isEqualTo(15);
        assertThat(QpackStaticTable.findNameIndex("content-type")).isEqualTo(44);
    }

    @Test
    void testFindNameIndexNotFound() {
        // Given/When/Then
        assertThat(QpackStaticTable.findNameIndex("x-custom")).isEqualTo(-1);
    }

    @Test
    void testInvalidIndex() {
        // Given/When/Then
        assertThatThrownBy(() -> QpackStaticTable.getEntry(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QpackStaticTable.getEntry(99))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testAllEntriesNonNull() {
        // Given/When/Then: every entry in the table should be non-null
        for (int i = 0; i < QpackStaticTable.getSize(); i++) {
            var entry = QpackStaticTable.getEntry(i);
            assertThat(entry).isNotNull();
            assertThat(entry.name()).isNotNull().isNotEmpty();
            assertThat(entry.value()).isNotNull();
        }
    }
}
