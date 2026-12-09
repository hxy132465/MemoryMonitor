plugins {
    id("com.android.application")
}

android {
    namespace = "dev.memorymonitor"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.memorymonitor"
        minSdk = 26
        targetSdk = 36
        versionCode = 46
        versionName = "5.13"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
