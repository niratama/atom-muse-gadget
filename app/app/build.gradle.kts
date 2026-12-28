plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Record 83 #24: keep versionCode/versionName in sync
// with app/build-manual.sh (the canonical build; it
// passes --version-code/--version-name to aapt2).
// This Gradle project is a secondary path: there is no
// gradlew wrapper in the repo and no CMake/NDK config,
// so Gradle does NOT build libsanotts.so — an APK from
// here would fail System.loadLibrary("sanotts") at
// runtime. What is wired up below is everything else
// build-manual.sh assembles by hand: the vendored
// lc3-kotlin sources and the sanoTTS model/dictionary
// assets (app/fetch-sanotts.sh must have run first).

val sanottsDir = rootProject.file("sanotts")
val sanottsAssetsDir =
    layout.buildDirectory.dir("generated/sanottsAssets")

val prepareSanottsAssets by tasks.registering(Copy::class) {
    doFirst {
        listOf(
            "saanotts-jp-v4-int8.bin",
            "k1-dict-438750.bin",
            "src/NOTICE.txt"
        ).forEach { name ->
            require(sanottsDir.resolve(name).isFile) {
                "missing app/sanotts/$name — " +
                    "run app/fetch-sanotts.sh first"
            }
        }
    }
    from(sanottsDir.resolve("saanotts-jp-v4-int8.bin")) {
        into("sanotts")
        rename { "model.bin" }
    }
    from(sanottsDir.resolve("k1-dict-438750.bin")) {
        into("sanotts")
        rename { "dict.bin" }
    }
    from(sanottsDir.resolve("src/NOTICE.txt")) {
        into("sanotts")
    }
    into(sanottsAssetsDir)
}

android {
    namespace = "jp.poi.atomgadget"
    compileSdk = 34

    defaultConfig {
        applicationId = "jp.poi.atomgadget"
        minSdk = 28
        targetSdk = 28
        versionCode = 152
        versionName = "0.20.45"
    }

    sourceSets {
        getByName("main") {
            // Vendored LC3 codec, compiled from source
            // by build-manual.sh the same way.
            java.srcDir(
                rootProject.file(
                    "third_party/lc3-kotlin/src"
                )
            )
            // Task provider: registers the copy as a
            // builtBy dependency of the assets source
            // set, so mergeAssets waits for it.
            assets.srcDir(prepareSanottsAssets)
        }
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

tasks.named("preBuild") {
    dependsOn(prepareSanottsAssets)
}

dependencies {
    implementation(kotlin("stdlib"))
}
