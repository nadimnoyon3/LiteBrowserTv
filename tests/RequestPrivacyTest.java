import com.lite.browser.RequestPrivacy;
import java.util.Map;

public class RequestPrivacyTest {
    public static void main(String[] args) {
        var rules = RequestPrivacy.INSTANCE;
        String source = "https://media.example.org/file";
        var headers = Map.of("Cookie","sample","authorization","sample","Referer","https://media.example.org/watch?private=test#fragment","User-Agent","TV");
        var same = rules.headers(source, "https://MEDIA.example.org:443/part", headers);
        if (!same.containsKey("Cookie") || !same.get("Referer").equals("https://media.example.org/watch?private=test")) throw new AssertionError();
        for (String url : new String[]{"https://cdn.example.org/part","https://media.example.org:9443/part","http://media.example.org/part"}) {
            var filtered = rules.headers(source, url, headers);
            if (filtered.containsKey("Cookie") || filtered.containsKey("authorization") ||
                    !"TV".equals(filtered.get("User-Agent")) || filtered.getOrDefault("Referer","").contains("private")) throw new AssertionError();
            if (url.startsWith("http:") && filtered.containsKey("Referer")) throw new AssertionError();
        }
        System.out.println("Passed same-origin, changed host, changed port, downgrade and referrer checks");
    }
}
