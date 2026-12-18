package eu.siacs.conversations.ui.util;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Local-only web link hygiene. Strips known tracking parameters from http(s) URLs before they are
 * opened or copied, and produces a compact domain/path representation for display. Non-web URIs
 * (xmpp:, geo:, tel:, mailto:, magnet:, attachment URIs) are left untouched.
 *
 * <p>The query string is rewritten by hand (never via a URI builder) so that duplicate parameters,
 * parameter order, {@code +}, empty values, parameters without {@code =}, and the fragment are all
 * preserved byte-for-byte. When nothing is removed the input string is returned unchanged.
 */
public final class WebLinkUtil {

    private static final int MAX_DISPLAY_URL_LENGTH = 64;
    private static final String ELLIPSIS = "…";

    // Exact tracking parameter names, matched case-insensitively. Extend here as needed.
    // "si" is intentionally NOT here: it is a two-letter YouTube parameter and uppercase
    // SI/Si/sI may be a functional parameter on other sites, so it is matched case-sensitively.
    private static final Set<String> TRACKING_PARAMS = Set.of(
            "fbclid", "gclid", "yclid", "msclkid", "mc_eid", "_hsenc", "_hs", "igshid", "mkt_tok");

    // Case-sensitive tracking names.
    private static final Set<String> TRACKING_PARAMS_CASE_SENSITIVE = Set.of("si");

    // Case-sensitive signature markers. If any is present the query is left untouched: the
    // signature may cover the whole query, so removing even a tracking parameter would break it.
    private static final Set<String> SIGNED_PARAMS = Set.of(
            "sig", "signature", "token", "X-Amz-Signature", "X-Amz-Credential", "X-Amz-Security-Token",
            "X-Goog-Signature", "X-Goog-Credential", "Signature", "hmac", "access_token");

    private WebLinkUtil() {}

    public static String stripTrackingParams(final String url) {
        if (url == null) return null;
        final int schemeEnd = url.indexOf("://");
        if (schemeEnd <= 0) return url;
        final String scheme = url.substring(0, schemeEnd);
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return url;

        // The query only runs up to the fragment; a '?' inside the fragment is part of it.
        final int fragmentStart = url.indexOf('#', schemeEnd + 3);
        final int searchEnd = fragmentStart >= 0 ? fragmentStart : url.length();
        final int queryStart = url.indexOf('?', schemeEnd + 3);
        if (queryStart < 0 || queryStart >= searchEnd) return url;

        final String[] pairs = url.substring(queryStart + 1, searchEnd).split("&", -1);
        for (final String pair : pairs) {
            if (isSignedParam(nameOf(pair))) return url;
        }

        final StringBuilder kept = new StringBuilder();
        boolean removed = false;
        for (final String pair : pairs) {
            if (isTrackingParam(nameOf(pair))) {
                removed = true;
                continue;
            }
            if (kept.length() > 0) kept.append('&');
            kept.append(pair);
        }
        if (!removed) return url;

        final String prefix = url.substring(0, queryStart);
        final String suffix = url.substring(searchEnd);
        return kept.length() == 0 ? prefix + suffix : prefix + '?' + kept + suffix;
    }

    /**
     * Compact domain/path rendering. The clickable span keeps the original URL (FixedURLSpan.getURL())
     * and ShareUtil's "copy link" copies it; manual selection/copy of the displayed text yields the
     * shortened form.
     */
    public static String displayUrl(final String url) {
        if (url == null || url.length() <= MAX_DISPLAY_URL_LENGTH) return url;
        if (!isWebUrl(url)) return url;
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (final Exception invalid) {
            // Dirty URL (space, unencoded |/{}/^, Unicode host, malformed authority): keep the
            // original display instead of failing rendering, matching android.net.Uri's leniency.
            return url;
        }
        String host = uri.getHost();
        if (host == null) {
            // e.g. http://my_host/path — URI rejects the underscore as a registered host name, so
            // getHost() is null; fall back to the raw authority to keep the visible domain.
            final String authority = uri.getRawAuthority();
            host = authority == null ? null : authorityHost(authority);
        }
        if (host == null || host.isEmpty()) return url;
        final String prefix = uri.getScheme() + "://" + host;
        final String path = uri.getRawPath();
        final String candidate = path == null || path.isEmpty() || "/".equals(path) ? prefix : prefix + path;
        if (candidate.length() >= MAX_DISPLAY_URL_LENGTH) {
            return candidate.substring(0, MAX_DISPLAY_URL_LENGTH - 1) + ELLIPSIS;
        }
        return candidate + ELLIPSIS;
    }

    private static String authorityHost(final String authority) {
        String host = authority;
        final int at = host.lastIndexOf('@');
        if (at >= 0) host = host.substring(at + 1);
        final int bracket = host.lastIndexOf(']');
        final int colon = host.lastIndexOf(':');
        if (colon > bracket) host = host.substring(0, colon);
        return host;
    }

    private static String nameOf(final String pair) {
        final int eq = pair.indexOf('=');
        return eq >= 0 ? pair.substring(0, eq) : pair;
    }

    private static boolean isWebUrl(final String url) {
        final int schemeEnd = url.indexOf("://");
        if (schemeEnd <= 0) return false;
        final String scheme = url.substring(0, schemeEnd);
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static boolean isTrackingParam(final String name) {
        final String lower = name.toLowerCase(Locale.US);
        return lower.startsWith("utm_") || TRACKING_PARAMS.contains(lower)
                || TRACKING_PARAMS_CASE_SENSITIVE.contains(name);
    }

    private static boolean isSignedParam(final String name) {
        return SIGNED_PARAMS.contains(name);
    }
}
