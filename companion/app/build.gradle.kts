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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
}
