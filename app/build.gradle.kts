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
            // The platform key of the ROM (a phh Android 12 GSI built with test-keys: SystemUI is signed with it, and so is framework-res).
            // Signed with it the app gets every "signature" permission (INJECT_EVENTS, ACCESS_SURFACE_FLINGER, STATUS_BAR_SERVICE, ...).
            // AOSP build/make/target/product/security/platform (public). SHA-1: 27:19:6E:38:6B:87:5E:76:AD:F7:00:E7:EA:84:E4:C6:EE:E3:3D:FA
            storeFile = file("platform.jks")
            storePassword = "android"
            keyAlias = "platform"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the platform key (see above).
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
