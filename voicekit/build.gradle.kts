plugins {
    id("com.android.library")
}

android {
    namespace = "cloud.voicekit.android"
    compileSdk = 36
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":voicekit-core"))
    implementation("androidx.core:core:1.17.0")
    // Google's libwebrtc built by LiveKit with renamed packages (livekit.org.webrtc), so it never
    // clashes with another WebRTC copy in the same app. Same version as the iOS SDK.
    implementation("io.github.webrtc-sdk:android-prefixed:150.7871.10")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
