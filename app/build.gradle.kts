import java.util.Properties

plugins { id("com.android.application") }

val signingProperties = Properties()
val signingFile = rootProject.file("keystore.properties")
if (signingFile.isFile) signingFile.inputStream().use { signingProperties.load(it) }
val signingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val releaseSigningReady = signingKeys.all { !signingProperties.getProperty(it).isNullOrBlank() } &&
    rootProject.file(signingProperties.getProperty("storeFile", "missing")).isFile
if (gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) } && !releaseSigningReady) {
    throw GradleException("Release signing is not configured. Run scripts/setup-keys.sh (Linux) or scripts\\setup-keys.ps1 (Windows) first.")
}

val appVersionName = providers.gradleProperty("sdm.version").get().trim()
val versionParts = appVersionName.split('.').mapNotNull { it.toIntOrNull() }
require(versionParts.size == 3 && versionParts.all { it >= 0 } && versionParts[1] < 100 && versionParts[2] < 100) {
    "sdm.version in gradle.properties must be X.Y.Z with Y,Z < 100 (got '$appVersionName')"
}
val appVersionCode = versionParts[0] * 10000 + versionParts[1] * 100 + versionParts[2]

android {
    namespace = "com.sdm.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.sdm.app"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        if (releaseSigningReady) create("release") {
            storeFile = rootProject.file(signingProperties.getProperty("storeFile"))
            storePassword = signingProperties.getProperty("storePassword")
            keyAlias = signingProperties.getProperty("keyAlias")
            keyPassword = signingProperties.getProperty("keyPassword")
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // yt-dlp + Python + QuickJS only (~16 MB arm64-v8a). Native MediaMuxer replaces the 35 MB FFmpeg library.
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
}
