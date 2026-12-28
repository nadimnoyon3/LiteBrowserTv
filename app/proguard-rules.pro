# Keep methods the web page calls through the blob-download bridge.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Media3 finds the FFmpeg audio renderer by reflection, and the decoder calls back from native code.
-keep class androidx.media3.decoder.ffmpeg.** { *; }

# libtorrent4j: the native library calls back into these Java classes by name.
-keep class org.libtorrent4j.swig.** { *; }
-keep class org.libtorrent4j.** { *; }
