package com.lite.browser;

import java.util.*;
import java.util.regex.*;

/** The text file is the only permanent source. Accept public Drive folders and image files. */
public final class DriveList {
    private static final Pattern LINK = Pattern.compile("https://drive\\.google\\.com/(?:drive/(?:u/\\d+/)?folders/|file/d/)([\\w-]{10,150})");
    private static final Pattern ITEM = Pattern.compile("<a\\s+href=\"https://drive\\.google\\.com/file/d/([\\w-]{10,150})/[^\"<>]*\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    public static String folder(String text) {
        Matcher m = LINK.matcher(text);
        while (m.find()) if (m.group().contains("/folders/")) return m.group(1);
        return null;
    }
    public static List<String> images(String text, boolean listing) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = (listing ? ITEM : LINK).matcher(text);
        while (m.find() && ids.size() < 500) {
            if (listing ? m.group(2).contains("/type/image/") : m.group().contains("/file/d/")) ids.add(m.group(1));
        }
        return new ArrayList<>(ids);
    }
    public static int next(List<String> ids, String last) {
        if (ids.isEmpty()) throw new IllegalArgumentException("No public images");
        return (ids.indexOf(last) + 1) % ids.size();
    }
}
