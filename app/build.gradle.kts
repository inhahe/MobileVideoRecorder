import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lithic.videorecorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lithic.videorecorder"
        minSdk = 26
        targetSdk = 35
        // Single source of truth for the version. Bump on every change (see CLAUDE.md):
        // versionName is the semver shown to users and names the APK, versionCode must strictly
        // increase or Android refuses the update.
        versionCode = 82
        versionName = "0.14.3"
    }

    // No Google-encrypted dependency list in the APK signing block, as in the voice recorder.
    dependenciesInfo {
        includeInApk = false
    }

    // Signed with the voice recorder's key (design.md, "Signing"): local.properties (per machine,
    // never committed) names it as debugKeystore=<path>, with forward slashes, since a .properties
    // file eats backslashes as escapes. Without that entry the build signs with the machine's own
    // debug key, whose APKs could not update an install made with this one.
    signingConfigs {
        getByName("debug") {
            val local = Properties()
            rootProject.file("local.properties").takeIf { it.isFile }?.reader()?.use { local.load(it) }
            local.getProperty("debugKeystore")?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
                storeFile = rootProject.file(path)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            vcsInfo.include = false
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }
}

// Fails unless the debug APK is signed with the release key, the certificate whose SHA-256 this
// pins (a public fingerprint, not a secret): the same key as the voice recorder's.
tasks.register("checkReleaseKey") {
    dependsOn("assembleDebug")
    val apk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
    doLast {
        val expected = "667f61111417c0384afd6cddb306cbfdbedaecb98245f56c7d759d008da688f8"
        val file = apk.get().asFile
        val result = com.android.apksig.ApkVerifier.Builder(file).build().verify()
        if (!result.isVerified) throw GradleException("$file does not verify: ${result.errors}")
        val signers = result.signerCertificates.map { cert ->
            MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString("") { "%02x".format(it) }
        }
        if (signers != listOf(expected)) {
            throw GradleException(
                "$file is signed with $signers, not the release key $expected: set debugKeystore= in " +
                    "local.properties to the release keystore (design.md, \"Signing\")."
            )
        }
        logger.lifecycle("Signed with the release key.")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // The camera screen's root (activity_main.xml), used directly, not only through Material.
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.1")

    testImplementation("junit:junit:4.13.2")
}
