plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "jav.dcm.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        // Same ID for debug and release: same app, debug just adds the debug UI.
        applicationId = "com.codrutsoft.jav.dcm"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            resValue("string", "app_name", "Jav DCM (debug)")
        }
        release {
            isMinifyEnabled = false
            resValue("string", "app_name", "Jav DCM")
            // TODO: real signing config. Debug key for now so the APK installs.
            signingConfig = signingConfigs.getByName("debug")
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
    // Release builds ship without Compose or the debug UI.
    debugImplementation(project(":debug-ui"))
    debugImplementation(libs.androidx.activity.compose)
    releaseCompileOnly(libs.compose.runtime)
}
