plugins {
    // Kotlin support is built into AGP 9 — no separate Kotlin plugin needed.
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.uxspace.spatial"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // android.util.Log is a stub in unit tests and throws by default.
            // The classes under test log; the tests are not about the logging.
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    // Head tracking feeds the camera through an onPose callback.
    implementation(project(":glasses"))

    // The 360° player's decoder. See the note in the version catalogue for why this
    // rather than libVLC.
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    // DASH sits beside HLS because the two split the streaming world between
    // them, and which one a URL turns out to be is not something the person
    // pasting it should have to know.
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.common)

    testImplementation(libs.junit)
    // org.json ships with Android but is a stub in unit tests; this is the real
    // implementation, so the Kodi provider's parsing can be tested on the JVM.
    testImplementation(libs.json)
}
