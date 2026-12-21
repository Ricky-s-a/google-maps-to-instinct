plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.ricky.mapsinstinct"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.ricky.mapsinstinct"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    // Connect IQ Mobile SDK for Android. The @aar notation is Garmin's
    // documented form; the AAR declares no transitive runtime
    // dependencies (verified via the debugRuntimeClasspath report).
    implementation("com.garmin.connectiq:ciq-companion-app-sdk:2.4.0@aar")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests; the android.jar stub throws "Stub!".
    testImplementation("org.json:json:20240303")
}
