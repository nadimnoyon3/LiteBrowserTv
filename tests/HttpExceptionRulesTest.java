import com.lite.browser.HttpExceptionRules;
public class HttpExceptionRulesTest {
    static int checks;
    static void check(boolean value) { if (!value) throw new AssertionError("Check " + checks); checks++; }
    public static void main(String[] args) {
        check("http://172.16.50.4".equals(HttpExceptionRules.canonicalOrigin("172.16.50.4")));
        check("http://example.com".equals(HttpExceptionRules.canonicalOrigin("HTTP://EXAMPLE.COM:80/path")));
        check(HttpExceptionRules.matches("http://172.16.50.4", "http://172.16.50.4/video"));
        check(!HttpExceptionRules.matches("http://172.16.50.4", "http://172.16.50.40"));
        check(!HttpExceptionRules.matches("http://example.com", "http://sub.example.com"));
        check(!HttpExceptionRules.matches("http://172.16.50.4", "http://172.16.50.4:8080"));
        check(!HttpExceptionRules.matches("http://172.16.50.4", "https://172.16.50.4"));
        check(HttpExceptionRules.canonicalOrigin("http://user:pass@172.16.50.4") == null);
        check(HttpExceptionRules.canonicalOrigin("https://172.16.50.4") == null);
        check(HttpExceptionRules.canonicalOrigin("ftp://172.16.50.4") == null);
        check(HttpExceptionRules.canonicalOrigin("http://*.example.com") == null);
        check(HttpExceptionRules.canonicalOrigin("http://example.com:65536") == null);
        check(HttpExceptionRules.canonicalOrigin("http://example.com:0") == null);
        check(HttpExceptionRules.canonicalOrigin("http://example.com:-2") == null);
        check(HttpExceptionRules.canonicalOrigin("http://example.com:bad") == null);
        check(HttpExceptionRules.matches("http://[::1]", "http://[::1]:80/path"));
        System.out.println(checks + " HTTP exception boundary checks passed");
    }
}
