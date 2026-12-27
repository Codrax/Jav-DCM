import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation(project(":debug-ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    // Plasma's job tracker for download progress (KdeJobs.kt): a D-Bus connection that stays open.
    implementation(libs.dbus.java.core)
    implementation(libs.dbus.java.unixsocket)
}

val dcmVersion = "0.1.6"

compose.desktop {
    application {
        mainClass = "jav.dcm.desktop.MainKt"
        // The release (owner: a CLI, run natively): createDistributable = bin/jav-dcm + its own Java runtime, no window,
        // runs without a display. Tarred as jav-dcm-<v>-linux-x64.tar.gz. Windows has to be built on Windows (jpackage).
        jvmArgs += listOf("-Djav.release=true", "-Djava.awt.headless=true", "-Djav.version=$dcmVersion")
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi, TargetFormat.Exe)
            packageName = "jav-dcm"
            packageVersion = dcmVersion
            modules("java.management", "jdk.management", "java.desktop", "java.naming", "java.net.http", "java.sql",
                "jdk.crypto.ec", "jdk.unsupported", "jdk.zipfs", "java.instrument", "jdk.security.auth")
        }
    }
}

tasks.register<JavaExec>("runDebug") {
    group = "application"
    description = "Run the DCM with the debug UI"
    dependsOn("jar")
    mainClass.set("jav.dcm.desktop.MainKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    args("--debug-ui")
    workingDir = rootProject.projectDir
}

// cliZip: the same CLI as plain jars (bin/jav-dcm sh + jav-dcm.bat + lib/*.jar), for a machine with Java 21+.
// The release is createDistributable (above).
tasks.register<Zip>("cliZip") {
    group = "distribution"
    dependsOn("jar")
    archiveFileName.set("jav-dcm-$dcmVersion.zip")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    into("jav-dcm-$dcmVersion") {
        from("dist") { filePermissions { unix("rwxr-xr-x") } }
        into("lib") {
            from(tasks.named<Jar>("jar"))
            from(sourceSets["main"].runtimeClasspath.filter { it.name.endsWith(".jar") })
        }
    }
}

tasks.register("printClasspath") {
    val cp = sourceSets["main"].runtimeClasspath
    val jar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    dependsOn("jar")
    doLast { println((listOf(jar.get().asFile) + cp.files).joinToString(":")) }
}
