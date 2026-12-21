plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "jp.poi.atomgadget"
    compileSdk = 34

    defaultConfig {
        applicationId = "jp.poi.atomgadget"
        minSdk = 28
        targetSdk = 28
        versionCode = 71
        versionName = "0.17.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation(kotlin("stdlib"))
    // VOICEVOX spike (record 53): local AAR fetched by
    // app/fetch-voicevox.sh; hand build is canonical here.
    implementation(files("../voicevox/voicevoxcore-android-0.17.1.aar"))
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("jakarta.validation:jakarta.validation-api:3.0.2")
    implementation("jakarta.annotation:jakarta.annotation-api:2.1.1")
}
