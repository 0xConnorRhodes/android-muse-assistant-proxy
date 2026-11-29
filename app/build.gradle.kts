import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Version is read from version.properties (gitignored, seeded and bumped
// by scripts/bin/android-release) so release bumps don't dirty the tracked
// build.gradle.kts. See configs/agents/skills/android-build-files.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

apply(from = rootProject.file("../local-secrets.gradle"))

fun localSecret(property: String, extract: String): String =
    (extra["localSecretLiteral"] as groovy.lang.Closure<*>).call(property, extract) as String

android {
    namespace = "com.connor.musevoice"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.connor.musevoice"
        minSdk = 30
        targetSdk = 35
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1"

        vectorDrawables { useSupportLibrary = true }

        buildConfigField(
            "String",
            "SOURCE_HASH",
            "\"SRCHASH:" + providers.gradleProperty("app.sourceHash").getOrElse("dev") + "\""
        )
        buildConfigField(
            "String",
            "API_BASE_URL",
            "\"https://api.example.com\""
        )
        // Same /wear/voice token the watch app bakes in (sops
        // api/voiceUploadToken); the endpoint accepts it for phone uploads
        // too and the server dedupes on the clip UUID.
        buildConfigField(
            "String",
            "WEAR_VOICE_TOKEN",
            localSecret("voiceUploadToken", """["api"]["voiceUploadToken"]""")
        )
        // SMS proxy: result documents go to the assistant-results CouchDB
        // database (Music Player's RemoteResults/ResultDocs pattern),
        // same admin credentials.
        buildConfigField(
            "String",
            "COUCH_URL",
            "\"https://db.example.com\""
        )
        buildConfigField(
            "String",
            "COUCH_USER",
            "\"connor\""
        )
        buildConfigField(
            "String",
            "COUCH_PASSWORD",
            localSecret("couchPassword", """["couchdb"]["adminPassword"]""")
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests { isIncludeAndroidResources = true }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")

    // Photo attachment: CameraX preview + still capture (rear camera,
    // flash off, tap anywhere). 1.4.x is the line that matches
    // compileSdk 35.
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // EXIF parsing for baking camera orientation into captured pixels
    // (PhotoOrientation.kt); the androidx library, not the framework
    // class, so unit tests exercise the real parser.
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Offline upload queue: clips are sent by WorkManager once a network
    // path exists, with retry/backoff.
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
