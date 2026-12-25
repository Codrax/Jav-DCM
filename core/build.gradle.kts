plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)

    jvm()

    android {
        namespace = "jav.dcm.core"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":link"))
            api(libs.coroutines.core)
            api(libs.serialization.json)
        }
        // Built on the link library (javax.net.ssl), same on JVM and Android: one folder for both.
        jvmMain { kotlin.srcDir("src/jvmShared/kotlin") }
        getByName("androidMain") { kotlin.srcDir("src/jvmShared/kotlin") }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}
