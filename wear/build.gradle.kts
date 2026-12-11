plugins {
    alias(libs.plugins.android.application)
    // AGP 9+ has built-in Kotlin; do NOT apply org.jetbrains.kotlin.android.
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.astoris.ursa.wear"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.astoris.ursa"
        // Wear OS 3+ (the modern Tiles API baseline).
        minSdk = 30
        targetSdk = 37
        // Literal, matching the app module. The watch app is sideloaded, not on
        // F-Droid, so its versionCode is bumped by hand alongside the app.
        versionCode = 10305
        versionName = "1.3.5"
    }

    // Release signing mirrors the app module: the keystore from CI secrets when present,
    // otherwise the debug key so local flavor release builds remain installable.
    signingConfigs {
        create("release") {
            System.getenv("ANDROID_KEYSTORE_PATH")?.let { path ->
                storeFile = file(path)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isPseudoLocalesEnabled = true
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("ANDROID_KEYSTORE_PATH") != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("fdroid") {
            dimension = "distribution"
        }
        create("github") {
            dimension = "distribution"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.named("main") {
        kotlin.directories.add("../shared/src/main/kotlin")
    }

    // Match the app: drop the AGP "Dependency metadata" signing block for F-Droid.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    // Wear surfaces. The GitHub flavor adds the Data Layer receiver dependency.
    implementation(libs.androidx.wear.tiles)
    implementation(libs.androidx.wear.protolayout)
    implementation(libs.androidx.wear.protolayout.material)
    implementation(libs.androidx.wear.watchface.complications.data.source.ktx)
    add("githubImplementation", libs.play.services.wearable)
    implementation(libs.guava) // ListenableFuture for TileService responses

    // networking: Ktor to poll a public Kuma status page (no auth, no GMS)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.tink.android)
    implementation(libs.socket.io.client) {
        exclude(group = "org.json", module = "json")
    }

    testImplementation(libs.junit)
}
