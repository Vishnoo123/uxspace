import java.util.Properties

plugins {
    // Kotlin support is built into AGP 9 — no separate Kotlin plugin needed.
    alias(libs.plugins.android.application)
    alias(libs.plugins.cyclonedx)
}

/**
 * The release signing credentials, from outside the repository.
 *
 * A signing key is an identity, not a build input: whoever holds it can publish
 * an update that every existing installation will accept. So it lives in the
 * user's home directory, not here, and this reads it if it is there.
 *
 * Absent, the release build still assembles — it just produces an unsigned APK
 * and says so. Failing the build instead would mean nobody can compile this
 * without first being handed a credential, which is a poor trade for a check
 * that only matters at the moment of publishing.
 */
val signingProperties: Properties? = listOf(
    File(System.getenv("UXSPACE_KEYSTORE_PROPERTIES") ?: ""),
    File(System.getProperty("user.home"), ".android/keys/uxspace-keystore.properties"),
    rootProject.file("keystore.properties"),
).firstOrNull { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "com.uxspace"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.uxspace"
        // Android 11. Not a conservative floor but a hard requirement: the
        // privileged helper is bootstrapped over wireless debugging, which
        // arrived in 11, and below it PrivilegedService reports UNSUPPORTED and
        // the app can do nothing at all. At 26 this was installable on phones
        // where the only thing it could do was say so.
        minSdk = 30
        targetSdk = 36
        // Bumped together, always: versionCode is what Android compares when
        // deciding whether an APK is an update, and versionName is what a
        // person reads. A build that raises one and not the other installs as
        // a downgrade or lies about what it is.
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        viewBinding = true
        aidl = true
        // BuildConfig.DEBUG gates the display-mode probe, which has to stay out
        // of a release build: it deliberately drives the panel into modes the
        // glasses may not support.
        buildConfig = true
    }

    signingConfigs {
        if (signingProperties != null) {
            create("release") {
                storeFile = file(signingProperties.getProperty("storeFile"))
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            if (signingConfig == null) {
                logger.warn(
                    "No signing credentials found — the release APK will be unsigned " +
                        "and cannot be installed. See docs/RELEASING.md.",
                )
            }
            // Shrinking is on, and the keep rules in proguard-rules.pro are the
            // part that matters: this app reaches its driver through JNI and its
            // privileged helper through AIDL, and neither is a call the shrinker
            // can see. Renaming either one produces a build that compiles,
            // installs, starts, and then cannot find a method that is right
            // there.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // On, and it found four real ones the moment it was: two calls to APIs
        // newer than the declared minimum, which crash rather than degrade on
        // the versions in between, and a pairing notification posted without
        // checking whether notifications were allowed — which is the only way
        // into the app and failed silently when they were not.
        abortOnError = true
        // Warnings stay warnings. There are a hundred of them and most are
        // style; turning them into errors now would mean turning this back off
        // again within the week.
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

/**
 * The bill of materials describes the APK, not the build.
 *
 * Left to itself the plugin walks every configuration and reports 237
 * components — Netty, gRPC, JaCoCo, Google's test platform. None of them are in
 * the artefact anyone installs; they are the machinery that produced it. An
 * inventory that lists them tells a security team to go and patch things that
 * were never shipped, and buries the handful that were.
 */
tasks.withType<org.cyclonedx.gradle.CycloneDxTask>().configureEach {
    includeConfigs.set(listOf("releaseRuntimeClasspath"))
    projectType.set("application")
    schemaVersion.set("1.6")
    outputName.set("bom")
    outputFormat.set("json")
    // The texts belong in THIRD-PARTY-NOTICES.md, not repeated two hundred
    // times inside an inventory meant to be read by tools.
    includeLicenseText.set(false)
}

dependencies {
    // JUnit only, already in the version catalogue. This module's tests read
    // resource files off disk and need nothing from Android.
    testImplementation(libs.junit)

    // Head tracking + the native VITURE SDK bridge, behind its own library.
    implementation(project(":glasses"))
    // The 3D workspace — camera, screens, GL renderer.
    implementation(project(":spatial"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Embedded ADB client — UxSpace activates its own shell-uid helper over Wireless
    // Debugging, with no separate Shizuku app. See docs/PRIVILEGE.md.
    implementation(libs.libadb.android)
    implementation(libs.conscrypt.android)
    implementation(libs.sun.security.android)
}
