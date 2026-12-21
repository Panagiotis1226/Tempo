import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tempo.player"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tempo.player"
        minSdk = 23            // Fire OS 6+ / Android 6+. Media3 does not support older.
        targetSdk = 34
        versionCode = (project.findProperty("versionCodeOverride") as String?)?.toInt() ?: 20
        versionName = (project.findProperty("versionNameOverride") as String?) ?: "2.4.0"
        // Where the app looks for a newer version. Empty turns the updater off.
        buildConfigField("String", "UPDATE_URL", "\"\"")
    }

    buildFeatures { buildConfig = true }

    // The release key is not in the repository. Put its details in keystore.properties (see
    // keystore.properties.example). An update must be signed with the same key as the installed
    // app, otherwise the device refuses to install it.
    val keystoreFile = rootProject.file("keystore.properties")
    val keystore = Properties().apply { if (keystoreFile.isFile) keystoreFile.inputStream().use { load(it) } }
    signingConfigs {
        if (keystore.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the release key the build still works, signed with the debug key.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            // A small JSON file next to the APK says which version is the newest; see Updater.kt.
            // -PupdateUrl=... points a test build somewhere else.
            val updateUrl = (project.findProperty("updateUrl") as String?)
                ?: "https://raw.githubusercontent.com/Panagiotis1226/Tempo/main/update.json"
            buildConfigField("String", "UPDATE_URL", "\"$updateUrl\"")
            // TV boxes and Fire TV are ARM. Dropping x86 halves the native decoder payload.
            // Pass -PallAbis to keep x86 as well, for running the release build in an emulator.
            if (!project.hasProperty("allAbis")) ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions { unitTests { isIncludeAndroidResources = true } }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    val media3 = "1.9.0"
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.leanback:leanback:1.2.0")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    // Software audio decoders (AC3, E-AC3, DTS, MP2...) for boxes whose firmware lacks them.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("io.coil-kt:coil:2.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
