plugins {
    id("com.android.application")
}

android {
    namespace = "com.tradeos.ai"
    compileSdk = 35
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.tradeos.ai"
        // Supports ALL Android tablets from Android 5.0 Lollipop (API 21) through Android 16!
        minSdk = 21
        targetSdk = 34
        versionCode = 2
        versionName = "1.1.0-lite"
    }

    androidResources {
        // Strip 85+ unused foreign language tables to minimize APK & on-disk footprint
        localeFilters += listOf("en")
    }

    signingConfigs {
        getByName("debug") {
            // Mandatory dual v1 (JAR) + v2 signing so BOTH older Android 5-7 tablets and modern Android 8-16 tablets install cleanly
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        dex {
            // Compress classes.dex inside the APK so low-storage tablets require minimal /data/app space
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/version-control-info.textproto",
                "DebugProbesKt.bin",
                "kotlin/**",
                "**/*.kotlin_metadata",
                "**/*.kotlin_builtins"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = false
        }
    }
}

dependencies {
    // Ultra-Lite Footprint: ZERO AppCompat, ZERO AndroidX bloat, ZERO OkHttp/Retrofit bloat!
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Automated Unit & Integration Tests (Pure JVM + SQLite JDBC + MockWebServer)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.xerial:sqlite-jdbc:3.47.1.0")
    testImplementation("org.json:json:20240303")
}
