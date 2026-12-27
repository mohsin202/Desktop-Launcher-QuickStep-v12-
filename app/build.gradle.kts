plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val sdkVer = (project.findProperty("desktop.sdk") as String).toInt()

android {
    namespace = "com.android.desktoplauncher"
    compileSdk = sdkVer

    defaultConfig {
        // Same package as the stock Trebuchet/Quickstep: the ROM (config_recentsComponentName) and SystemUI look for exactly this name.
        applicationId = "com.android.launcher3"
        minSdk = 31
        targetSdk = 34
        versionCode = 1
        versionName = "1.0-android12"
    }

    // One fixed signing key for every build (kept in the repository), so each new APK installs over the old one
    // without uninstalling it first. Without this GitHub creates a new random debug key for every build.
    signingConfigs {
        getByName("debug") {
            // The AOSP testkey: the key the ROM (and its original Trebuchet) is signed with, same as the Trebuchet build uses
            // (android_build/target/product/security/testkey, public). Signed with it the app gets every "signature" permission.
            // SHA-1 of the certificate: 61:ED:37:7E:85:D3:86:A8:DF:EE:6B:86:4B:D8:5B:0B:FA:A5:AF:81
            storeFile = file("testkey.jks")
            storePassword = "android"
            keyAlias = "testkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the AOSP testkey (see above).
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Android 7-8 lack some newer Java classes (java.time, Optional, …)
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { aidl = true }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    // hidden framework classes, compile-time stubs only (the real ones are in the system)
    compileOnly(files("libs/hidden-stubs.jar"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
