plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.videodownloader"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.videodownloader"
        minSdk = 24
        targetSdk = 34
        versionCode = (findProperty("testCode") as String?)?.toInt() ?: 5
        versionName = findProperty("testName") as String? ?: "0.4.1"
        // Where the app looks for updates. -PupdateUrl=http://... points a test build at a local server.
        val test = findProperty("updateUrl") as String?
        resValue("string", "update_url", test ?: "https://github.com/redone310413/VideoDownloader/releases/latest/download/update.json")
        manifestPlaceholders["cleartext"] = (test != null).toString()
    }
    // One small APK per processor type instead of one big APK.
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "armeabi-v7a"); isUniversalApk = false } }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug") // updates install only over the same key
        }
    }
    packaging {
        // The engine is run as a program, so it must be extracted at install time.
        jniLibs { useLegacyPackaging = true; pickFirsts += "**/libpython.zip.so"; keepDebugSymbols += "**/*.so" }
        resources { excludes += setOf("META-INF/**", "kotlin/**", "**/*.kotlin_builtins", "DebugProbesKt.bin") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    dependenciesInfo { includeInApk = false }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    lint { checkReleaseBuilds = false }
}

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1") {
        exclude(group = "androidx.appcompat"); exclude(group = "androidx.core")
    }
    testImplementation("de.sciss:jump3r:1.0.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.json:json:20240303")
}
