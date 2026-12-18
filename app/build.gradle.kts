plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// OAuth redirect scheme for the Google Drive backup sign-in flow: the scheme
// part of the Android client ID bundled in assets/google-oauth.json. It must
// be known at manifest-merge time, so it is read here from the very same file
// the WebView reads at runtime. Falls back to a never-matching placeholder.
val oauthRedirectScheme: String = run {
    val configFile = file("src/main/assets/google-oauth.json")
    if (configFile.exists()) {
        Regex("com\\.googleusercontent\\.apps\\.\\d+").find(configFile.readText())?.value
    } else {
        null
    }
} ?: "com.pocketledger.app.oauthdisabled"

android {
    namespace = "com.pocketledger.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pocketledger.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        manifestPlaceholders += mapOf("oauthRedirectScheme" to oauthRedirectScheme)
    }

    buildTypes {
        release {
            // No obfuscation needed for a WebView shell; keeps release builds simple.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), file("proguard-rules.pro"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // WebViewAssetLoader: serves bundled assets over a secure https origin so
    // localStorage / manifest behave exactly like a real website.
    implementation("androidx.webkit:webkit:1.12.1")
}
