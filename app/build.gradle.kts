plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "app.gsmgw"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.gsmgw"
        minSdk = 31
        targetSdk = 35
        versionCode = 22
        versionName = "0.8.2"
    }
    buildFeatures { buildConfig = true }
    // Fixed key for test builds, so a new version installs over the old one and keeps pairing and
    // permissions. It is public: sign the version you sell with your own private key.
    signingConfigs {
        getByName("debug") {
            storeFile = file("test-signing.p12")
            storeType = "PKCS12"
            storePassword = "gsmgw-test"
            keyAlias = "gsmgw"
            keyPassword = "gsmgw-test"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.annotation:annotation:1.9.1")
    // TLS 1.3 + keying-material export for ADB pairing (used by the bundled LibADB code)
    implementation("org.conscrypt:conscrypt-android:2.5.2")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
}
