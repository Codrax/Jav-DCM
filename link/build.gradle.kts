plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
}


kotlin {
    jvmToolchain(21)

    jvm()

    android {
        namespace = "jav.link"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.coroutines.core)
            api(libs.serialization.json)
        }
        // TLS (javax.net.ssl) and certificate generation (BouncyCastle) are the same on the JVM and Android:
        // one folder compiled into both targets.
        jvmMain {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies { implementation(libs.bouncycastle.pkix); implementation(libs.ktor.client.cio); implementation(libs.ktor.client.websockets) }
        }
        getByName("androidMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies { implementation(libs.bouncycastle.pkix); implementation(libs.ktor.client.cio); implementation(libs.ktor.client.websockets) }
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
    }
}
