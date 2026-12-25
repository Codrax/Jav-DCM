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
}

compose.desktop {
    application {
        mainClass = "jav.dcm.desktop.MainKt"
        nativeDistributions {
            // Linux and Windows executables: `createDistributable` gives a folder with bin/jav-dcm(.exe) + bundled JRE.
            targetFormats(TargetFormat.Deb, TargetFormat.Msi, TargetFormat.Exe)
            packageName = "jav-dcm"
            packageVersion = "0.1.0"
            modules("java.management", "jdk.management", "java.desktop")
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

tasks.register("printClasspath") {
    val cp = sourceSets["main"].runtimeClasspath
    val jar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    dependsOn("jar")
    doLast { println((listOf(jar.get().asFile) + cp.files).joinToString(":")) }
}
