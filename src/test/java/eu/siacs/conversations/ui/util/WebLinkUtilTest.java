package eu.siacs.conversations.ui.util;

import static org.junit.Assert.*;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class WebLinkUtilTest {

    // --- stripTrackingParams: removal ---

    @Test
    public void stripTrackingParamsRemovesKnownTrackers() {
        assertEquals("https://example.com/page",
                WebLinkUtil.stripTrackingParams(
                        "https://example.com/page?utm_source=src&utm_medium=med&utm_campaign=cp"));
        assertEquals("https://example.com/page",
                WebLinkUtil.stripTrackingParams("https://example.com/page?fbclid=abc"));
        assertEquals("https://example.com/page",
                WebLinkUtil.stripTrackingParams("https://example.com/page?gclid=def"));
    }

    @Test
    public void stripTrackingParamsRemovesExtendedExactTrackers() {
        assertEquals("https://example.com/page",
                WebLinkUtil.stripTrackingParams("https://example.com/page?yclid=1&msclkid=2&mc_eid=3"));
        assertEquals("https://example.com/page",
                WebLinkUtil.stripTrackingParams("https://example.com/page?_hsenc=a&_hs=b&igshid=c&mkt_tok=e"));
    }

    @Test
    public void stripTrackingParamsMatchesSiCaseSensitively() {
        assertEquals("https://example.com/p",
                WebLinkUtil.stripTrackingParams("https://example.com/p?si=abc&utm_source=x"));
        assertEquals("https://example.com/p?SI=abc",
                WebLinkUtil.stripTrackingParams("https://example.com/p?SI=abc&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesFunctionalAndUnknownParams() {
        assertEquals("https://example.com/page?id=42&sort=asc",
                WebLinkUtil.stripTrackingParams("https://example.com/page?id=42&utm_source=x&sort=asc"));
        assertEquals("https://example.com/page?foo=bar",
                WebLinkUtil.stripTrackingParams("https://example.com/page?foo=bar&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesEncoding() {
        assertEquals("https://example.com/search?q=hello%20world",
                WebLinkUtil.stripTrackingParams("https://example.com/search?q=hello%20world&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesPlusInQuery() {
        assertEquals("https://example.com/search?q=a+b",
                WebLinkUtil.stripTrackingParams("https://example.com/search?q=a+b&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesDuplicatesAndOrder() {
        assertEquals("https://example.com/p?a=1&a=2",
                WebLinkUtil.stripTrackingParams("https://example.com/p?a=1&a=2&utm_source=x"));
        assertEquals("https://example.com/p?b=2&a=1",
                WebLinkUtil.stripTrackingParams("https://example.com/p?b=2&a=1&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesValuelessAndEmptyParams() {
        assertEquals("https://example.com/p?flag",
                WebLinkUtil.stripTrackingParams("https://example.com/p?flag&utm_source=x"));
        assertEquals("https://example.com/p?a=",
                WebLinkUtil.stripTrackingParams("https://example.com/p?a=&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsRemovesWholeQueryWhenOnlyTrackers() {
        assertEquals("https://example.com/p",
                WebLinkUtil.stripTrackingParams("https://example.com/p?utm_source=a&fbclid=b"));
        assertEquals("https://example.com/p",
                WebLinkUtil.stripTrackingParams("https://example.com/p?utm_source=a&utm_source=b"));
    }

    @Test
    public void stripTrackingParamsDropsQueryButKeepsFragment() {
        assertEquals("https://example.com#sec",
                WebLinkUtil.stripTrackingParams("https://example.com?utm_source=x#sec"));
    }

    @Test
    public void stripTrackingParamsPreservesCaseAndPortAndUserinfo() {
        assertEquals("HTTP://EXAMPLE.COM/Path",
                WebLinkUtil.stripTrackingParams("HTTP://EXAMPLE.COM/Path?utm_source=x"));
        assertEquals("https://user:pass@example.com:8443/p",
                WebLinkUtil.stripTrackingParams("https://user:pass@example.com:8443/p?utm_source=x"));
    }

    @Test
    public void stripTrackingParamsDropsOnlyQueryForPathlessUrl() {
        // Decided: no trailing slash is added.
        assertEquals("https://example.com",
                WebLinkUtil.stripTrackingParams("https://example.com?utm_source=x"));
    }

    @Test
    public void stripTrackingParamsPreservesTrailingSlash() {
        assertEquals("https://example.com/",
                WebLinkUtil.stripTrackingParams("https://example.com/?utm_source=x"));
    }

    @Test
    public void stripTrackingParamsReturnsSameStringWhenNothingRemoved() {
        final String url = "https://example.com/p?q=1&r=two";
        assertSame(url, WebLinkUtil.stripTrackingParams(url));
    }

    // --- stripTrackingParams: signed links and non-web URIs ---

    @Test
    public void stripTrackingParamsLeavesSignedLinkUntouched() {
        assertEquals("https://example.com/p?sig=abc&utm_source=x",
                WebLinkUtil.stripTrackingParams("https://example.com/p?sig=abc&utm_source=x"));
        assertEquals("https://example.com/p?token=abc&fbclid=x",
                WebLinkUtil.stripTrackingParams("https://example.com/p?token=abc&fbclid=x"));
        assertEquals("https://example.com/p?X-Amz-Signature=abc&utm_source=x",
                WebLinkUtil.stripTrackingParams("https://example.com/p?X-Amz-Signature=abc&utm_source=x"));
        assertEquals("https://example.com/p?Signature=abc&utm_source=x",
                WebLinkUtil.stripTrackingParams("https://example.com/p?Signature=abc&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsLeavesGcsSignedLinkUntouched() {
        assertEquals("https://storage.googleapis.com/b/o?X-Goog-Signature=abc&utm_source=x",
                WebLinkUtil.stripTrackingParams(
                        "https://storage.googleapis.com/b/o?X-Goog-Signature=abc&utm_source=x"));
    }

    @Test
    public void stripTrackingParamsLeavesSignedLinkWithFragmentUntouched() {
        assertEquals("https://example.com?token=abc&utm_source=x#sec",
                WebLinkUtil.stripTrackingParams("https://example.com?token=abc&utm_source=x#sec"));
    }

    @Test
    public void stripTrackingParamsLeavesFragmentQuestionMarkUntouched() {
        assertEquals("https://example.com/p#?utm_source=x",
                WebLinkUtil.stripTrackingParams("https://example.com/p#?utm_source=x"));
    }

    @Test
    public void stripTrackingParamsLeavesNonWebUrisUntouched() {
        assertEquals("xmpp:user@example.com", WebLinkUtil.stripTrackingParams("xmpp:user@example.com"));
        assertEquals("geo:37.0,-122.0?q=37.0,-122.0",
                WebLinkUtil.stripTrackingParams("geo:37.0,-122.0?q=37.0,-122.0"));
        assertEquals("tel:+1234567890", WebLinkUtil.stripTrackingParams("tel:+1234567890"));
        assertEquals("mailto:a@example.com?subject=hi", WebLinkUtil.stripTrackingParams("mailto:a@example.com?subject=hi"));
        assertEquals("magnet:?xt=urn:btih:abc", WebLinkUtil.stripTrackingParams("magnet:?xt=urn:btih:abc"));
    }

    @Test
    public void stripTrackingParamsLeavesNoQueryUrlsUntouched() {
        assertEquals("https://example.com/page", WebLinkUtil.stripTrackingParams("https://example.com/page"));
    }

    @Test
    public void stripAndDisplayHandleNullAndEmpty() {
        assertNull(WebLinkUtil.stripTrackingParams(null));
        assertEquals("", WebLinkUtil.stripTrackingParams(""));
        assertNull(WebLinkUtil.displayUrl(null));
        assertEquals("", WebLinkUtil.displayUrl(""));
    }

    // --- displayUrl ---

    @Test
    public void displayUrlShortensLongUrlsAndKeepsDomain() {
        final String longUrl =
                "https://example.com/a/very/long/path/with/many/segments/and/even/more/segments?query=value";
        final String display = WebLinkUtil.displayUrl(longUrl);
        assertTrue(display.startsWith("https://example.com/"));
        assertTrue(display.endsWith("…"));
        assertTrue(display.length() <= 64);
        assertFalse(display.contains("query=value"));
    }

    @Test
    public void displayUrlLeavesShortAndNonWebUrlsUnchanged() {
        assertEquals("https://example.com", WebLinkUtil.displayUrl("https://example.com"));
        assertEquals("xmpp:user@example.com", WebLinkUtil.displayUrl("xmpp:user@example.com"));
    }

    @Test
    public void displayUrlPreservesPathlessUrl() {
        assertEquals("https://example.com", WebLinkUtil.displayUrl("https://example.com"));
        assertEquals("https://example.com/", WebLinkUtil.displayUrl("https://example.com/"));
    }

    @Test
    public void displayUrlKeepsMalformedUrlsWithoutCrashing() {
        final String withSpace = "https://example.com/" + "a".repeat(80) + " with space";
        assertEquals(withSpace, WebLinkUtil.displayUrl(withSpace));

        final String withPipe = "https://example.com/" + "a".repeat(80) + "|x";
        assertEquals(withPipe, WebLinkUtil.displayUrl(withPipe));
    }

    @Test
    public void displayUrlShortensUnicodeHostViaAuthorityFallback() {
        final String url = "https://пример.рф/" + "п".repeat(80);
        final String display = WebLinkUtil.displayUrl(url);
        assertTrue(display.startsWith("https://пример.рф/"));
        assertTrue(display.endsWith("…"));
    }

    @Test
    public void displayUrlHandlesAuthorityWithoutRegisteredHost() {
        final String url = "http://my_host/" + "a".repeat(100);
        final String display = WebLinkUtil.displayUrl(url);
        assertTrue(display.startsWith("http://my_host/"));
        assertTrue(display.endsWith("…"));
    }

    @Test
    public void displayUrlPreservesIpv6Literal() {
        assertEquals("http://[::1]:8080/", WebLinkUtil.displayUrl("http://[::1]:8080/"));
    }

    @Test
    public void displayUrlReturnsOriginalWhenAuthorityIsEmpty() {
        final String url = "https:///" + "a".repeat(80);
        assertEquals(url, WebLinkUtil.displayUrl(url));
    }

    @Test
    public void stripTrackingParamsPreservesEmptyQuery() {
        assertEquals("https://example.com?", WebLinkUtil.stripTrackingParams("https://example.com?"));
    }

    @Test
    public void stripTrackingParamsPreservesQuestionMarkInsideQuery() {
        assertEquals("https://example.com/p?a=1?b=2",
                WebLinkUtil.stripTrackingParams("https://example.com/p?a=1?b=2&utm_source=x"));
    }
}
