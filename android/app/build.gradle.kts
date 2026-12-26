import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.tasks.testing.Test

// API keys live in android/secrets.properties (gitignored, never commit).
// Copy secrets.properties.example and fill in your own key.
val secrets = Properties().apply {
    val file = rootProject.file("secrets.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val googleRoutesApiKey = secrets.getProperty("GOOGLE_ROUTES_API_KEY", "")
// Dedicated Routes-only key for watch auto-reroute (issues #12,
// #119; ADR-0008). Optional: when unset the app falls back to
// the main key above (single-key operation until distribution,
// issue #146).
val googleRerouteApiKey = secrets.getProperty("GOOGLE_REROUTE_API_KEY", "")

// Short commit shown in the app so phone/watch builds can be matched
// during real-device checks (issue #67). "dev" outside a git checkout.
val gitCommit = try {
    val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
        .directory(rootProject.projectDir.parentFile)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText().trim()
    if (process.waitFor() == 0 && output.isNotEmpty()) output else "dev"
} catch (e: Exception) {
    "dev"
}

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
        buildConfigField("String", "GOOGLE_ROUTES_API_KEY", "\"$googleRoutesApiKey\"")
        buildConfigField("String", "GOOGLE_REROUTE_API_KEY", "\"$googleRerouteApiKey\"")
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes { release { isMinifyEnabled = false } }
    buildFeatures { buildConfig = true }
    // Robolectric needs the merged Android resources on the unit
    // test classpath to inflate the activity and dialogs (#43).
    testOptions { unitTests { isIncludeAndroidResources = true } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    // Connect IQ Mobile SDK for Android. The @aar notation is Garmin's
    // documented form; the AAR declares no transitive runtime
    // dependencies (verified via the debugRuntimeClasspath report).
    implementation("com.garmin.connectiq:ciq-companion-app-sdk:2.4.0@aar")
    // FileProvider for handing the GPX course to Garmin Connect (issue #50).
    implementation("androidx.core:core:1.13.1")
    // Material 3 components (cards, pill buttons, dialogs, DayNight
    // theme) for the entry screen (issue #123). 1.12.0 is the stable
    // line matching compileSdk 35 / AGP 8.7; it brings AppCompat and
    // AndroidX Core transitively.
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests; the android.jar stub throws "Stub!".
    testImplementation("org.json:json:20240303")
    // Robolectric 4.14.1 is the release line built against AGP
    // 8.7.x with API 35 support; it runs the share-intent UI path
    // on the JVM in every CI run (#43).
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    // Instrumented tests on the CI / PC emulator (#43). Versions
    // are the AndroidX Test 1.6/3.6 line matching AGP 8.7.3.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

// Re-generate BuildConfig when the (gitignored) secrets file appears or
// changes, so adding an API key after a key-less build takes effect
// without a manual clean.
val secretsFile = rootProject.file("secrets.properties")
tasks.matching { it.name.startsWith("generate") && it.name.endsWith("BuildConfig") }
    .configureEach {
        // Hash only, so the key itself is not stored in Gradle metadata.
        inputs.property(
            "secretsPropertiesHash",
            if (secretsFile.exists()) {
                MessageDigest.getInstance("SHA-256")
                    .digest(secretsFile.readBytes())
                    .joinToString("") { "%02x".format(it) }
            } else {
                ""
            },
        )
    }

// Robolectric downloads its android-all runtime from Maven at test
// execution time by default; that made CI flaky (IOException in
// MavenArtifactFetcher). Resolve the exact jar Robolectric 4.14.1
// wants for API 35 through Gradle instead (cached, checksummed by
// Gradle) and run Robolectric offline against it.
val robolectricAndroidAll by configurations.creating
dependencies {
    robolectricAndroidAll(
        "org.robolectric:android-all-instrumented:15-robolectric-12650502-i7",
    )
}
val robolectricDepsDir = layout.buildDirectory.dir("robolectric-deps")
val copyRobolectricDeps by tasks.registering(Copy::class) {
    from(robolectricAndroidAll)
    into(robolectricDepsDir)
}
tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricDeps)
    systemProperty("robolectric.offline", "true")
    systemProperty(
        "robolectric.dependency.dir",
        robolectricDepsDir.get().asFile.absolutePath,
    )
}
