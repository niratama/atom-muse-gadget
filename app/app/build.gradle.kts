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
        versionCode = 8
        versionName = "0.3.4-m2"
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
}
