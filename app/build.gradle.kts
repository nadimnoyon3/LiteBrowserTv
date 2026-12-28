import java.net.URI

plugins {
    id("com.android.application")
}

android {
    buildFeatures { buildConfig = true }
    val privacyUrl = providers.environmentVariable("LITE_PRIVACY_URL").orElse("").get()
    require(privacyUrl.isEmpty() || (privacyUrl.startsWith("https://") && URI(privacyUrl).host != null))
    namespace = "com.lite.browser"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.lite.browser"
        minSdk = 26
        targetSdk = 37
        versionCode = 18
        versionName = "18-tv"
        buildConfigField("String", "PRIVACY_URL", "\"${privacyUrl}\"")
        // Only ship ABIs for which both FFmpeg and libtorrent are available.
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    val qaSigning = providers.gradleProperty("qaSigning").orNull == "true"
    val uploadStore = providers.environmentVariable("LITE_UPLOAD_STORE").orNull
    if (uploadStore != null && !qaSigning) {
        require(privacyUrl.isNotBlank()) { "Set LITE_PRIVACY_URL to the published privacy policy before signing." }
        signingConfigs.create("upload") {
            storeFile = file(uploadStore)
            storePassword = providers.environmentVariable("LITE_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("LITE_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("LITE_KEY_PASSWORD").get()
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                qaSigning -> signingConfigs.getByName("debug")
                uploadStore != null -> signingConfigs.getByName("upload")
                else -> null
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources.excludes += setOf("kotlin/**", "META-INF/*.kotlin_module", "META-INF/*.version", "DebugProbesKt.bin")
        jniLibs.useLegacyPackaging = true // compress the FFmpeg library inside the APK: smaller download
    }

    // One small APK per phone CPU type instead of one big one.
    // arm64-v8a: almost all phones from the last 8 years. armeabi-v7a: older/budget phones. x86_64: emulator.
    splits {
        abi {
            isEnable = qaSigning // Play generates splits from the bundle
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            // A single sideload APK also works on TV boxes running a 32-bit OS on a 64-bit CPU.
            isUniversalApk = true
        }
    }
}

dependencies {
    // Media3 (ExoPlayer) powers the built-in player: MKV/MP4/WebM/AVI/FLV/TS/HLS, multiple audio
    // tracks, and SRT/VTT/ASS/embedded subtitles.
    val media3 = "1.9.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-ui:$media3") // only its SubtitleView is used
    // FFmpeg audio decoder: AC3, E-AC3 (Dolby Digital Plus), DTS, TrueHD and more,
    // for phones whose own decoders don't handle them. Built against Media3 1.9.0.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    // HTTP client for the app's own connections (downloads, dictionary, list updates), so they can
    // resolve names with DNS-over-HTTPS. Respects the network security config (pins, cleartext rules).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    // BitTorrent (magnet links and .torrent files): libtorrent, the engine qBittorrent and Deluge use.
    val lt4j = "2.1.0-39"
    implementation("org.libtorrent4j:libtorrent4j:$lt4j")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:$lt4j")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:$lt4j")
    implementation("org.libtorrent4j:libtorrent4j-android-x86_64:$lt4j")
}

// Pure JVM boundary checks: no Android device or external test dependency required.
val compileHttpRulesTest by tasks.registering(JavaCompile::class) {
    source("src/main/java/com/lite/browser/HttpExceptionRules.java", "../tests/HttpExceptionRulesTest.java")
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("httpRulesTest"))
}
val testHttpRules by tasks.registering(JavaExec::class) {
    dependsOn(compileHttpRulesTest)
    classpath = files(compileHttpRulesTest.flatMap { it.destinationDirectory })
    mainClass.set("HttpExceptionRulesTest")
}
tasks.matching { it.name == "lintRelease" }.configureEach { dependsOn(testHttpRules) }

