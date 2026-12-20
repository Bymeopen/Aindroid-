// SPDX-License-Identifier: GPL-3.0-or-later
plugins {
    id("com.android.application")
}

base {
    archivesName.set("aindroid")
}

android {
    namespace = "com.byme.aindroid"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.byme.aindroid"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1-m1"
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
        // targetSdk 36 disengaja: AGP 8.13.2 tidak mengenali platform android-37.0 (lihat README).
        disable += "OldTargetApi"
        htmlReport = true
        textReport = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
