package com.lite.browser;
import java.net.URI;
import java.util.Locale;
/** Exact HTTP origins only; never certificate or authentication exceptions. */
public final class HttpExceptionRules {
    private HttpExceptionRules() {}
    public static String canonicalOrigin(String input) {
        try {
            String value = input.trim();
            if (!value.contains("://")) value = "http://" + value;
            URI uri = new URI(value);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getHost() == null) return null;
            int port = uri.getPort();
            if (port == 0 || port < -1 || port > 65535) return null;
            return "http://" + uri.getHost().toLowerCase(Locale.ROOT) + (port == -1 || port == 80 ? "" : ":" + port);
        } catch (Exception ignored) { return null; }
    }
    public static boolean matches(String origin, String url) {
        return url.regionMatches(true, 0, "http://", 0, 7) && origin.equals(canonicalOrigin(url));
    }
}
