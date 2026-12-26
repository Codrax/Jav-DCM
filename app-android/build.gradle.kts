import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "jav.dcm.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        // Same ID for debug and release: the same app with the same UI (owner: the release has the debug version's UI).
        applicationId = "com.codrutsoft.jav.dcm"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "0.1.1"
    }

    // Release signing: local.properties `dcm.signing=/path/to/keystore.properties` (storeFile, storePassword, keyAlias,
    // keyPassword), kept outside the repo. Without it the release APK is signed with the debug key.
    val signingProps = Properties().also { p ->
        val local = rootProject.file("local.properties")
        if (local.isFile) local.inputStream().use { p.load(it) }
    }.getProperty("dcm.signing")?.let { File(it) }?.takeIf { it.isFile }?.let { f ->
        Properties().also { p -> f.inputStream().use { p.load(it) } }
    }
    signingConfigs {
        if (signingProps != null) create("release") {
            storeFile = file(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug {
            resValue("string", "app_name", "Jav DCM (debug)")
        }
        release {
            isMinifyEnabled = false
            resValue("string", "app_name", "Jav DCM")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures { resValues = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources.excludes += listOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/*.kotlin_module")
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":android-host"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // Both builds have the UI (owner).
    implementation(project(":debug-ui"))
    implementation(libs.androidx.activity.compose)
}
