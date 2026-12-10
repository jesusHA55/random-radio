import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.gtaradio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gtaradio"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.3"
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"${localProps.getProperty("spotify.clientId", "")}\"")
        buildConfigField("String", "SPOTIFY_REDIRECT_URI", "\"gtaradio://callback\"")
        // Spotify auth library: its login activity catches the redirect gtaradio://callback
        manifestPlaceholders["redirectSchemeName"] = "gtaradio"
        manifestPlaceholders["redirectHostName"] = "callback"
    }

    // One fixed signing key, so the SHA-1 registered with Spotify stays valid across builds
    // (CI writes app/radio.keystore from a secret; locally, put it there yourself).
    val keystore = file("radio.keystore")
    val keystorePassword = System.getenv("KEYSTORE_PASSWORD") ?: localProps.getProperty("keystore.password", "")
    signingConfigs {
        create("radio") {
            storeFile = keystore
            storePassword = keystorePassword
            keyAlias = "radio"
            keyPassword = keystorePassword
        }
    }
    buildTypes {
        getByName("debug") {
            if (keystore.exists()) signingConfig = signingConfigs.getByName("radio")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Spotify SDKs: download spotify-app-remote-release-*.aar and spotify-auth-release-*.aar from
    // https://github.com/spotify/android-sdk/releases into app/libs/ (CI does this automatically).
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    implementation("com.google.code.gson:gson:2.11.0") // required by the App Remote SDK
    implementation("androidx.browser:browser:1.8.0")   // required by the auth SDK

    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("com.google.guava:guava:33.3.1-android")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
