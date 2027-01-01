import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Version is read from version.properties (gitignored, seeded and bumped
// by the release tooling) so release bumps don't dirty the tracked
// build.gradle.kts.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

android {
    namespace = "com.connor.musevoice"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.connor.musevoice"
        minSdk = 24
        targetSdk = 35
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "1"

        vectorDrawables { useSupportLibrary = true }

        buildConfigField(
            "String",
            "SOURCE_HASH",
            "\"SRCHASH:" + providers.gradleProperty("app.sourceHash").getOrElse("dev") + "\""
        )
        // No server addresses or credentials are baked into the build:
        // the voice server and the results database are configured
        // on-device in Settings (see ServerSettings.kt).
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // java.time (CalendarCommands date parsing, SmsResults timestamps)
        // on API 24/25 via desugared jdk libs; API 26+ devices get the
        // framework implementations.
        isCoreLibraryDesugaringEnabled = true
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
    // Conscrypt ships Android native code: on the JVM it would shadow
    // Robolectric's bundled JVM conscrypt and every unit test fails to
    // load a JNI lib that does not exist there. Unit tests never exercise
    // the provider (the API 29+ gate in Tls.install keeps Robolectric's
    // emulated API level away from it), so keep it off the test classpath.
    configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }
        .configureEach {
            exclude(group = "org.conscrypt", module = "conscrypt-android")
        }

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

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // Modern TLS implementation for the API 24 floor: Android 7's platform
    // TLS stack cannot negotiate current ECDSA server certificates. The
    // provider is installed at app startup and paired with the bundled CA
    // roots; see data/Tls.kt and docs/bundled-tls-roots.md.
    implementation("org.conscrypt:conscrypt-android:2.10.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
