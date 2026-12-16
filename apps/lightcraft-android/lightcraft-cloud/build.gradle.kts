import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The shared storage library: LightCraft's distributed-storage format (vault, encrypted blobs,
// manifest, Google Drive) and the library Shutterkeep manages. Its one source is here, in
// Shutterkeep's repository; other apps (Shutterlink) hold a checked copy (tools/shared-library).
// Plain JVM, no Android: tested here and against LightCraft's own Rust code (tools/lightcraft-interop).
plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // the library's own code (and its tests) may use what only the storage manager uses
        optIn.add("com.githin.nikontransfer.cloud.StorageManagerApi")
    }
}

dependencies {
    api(libs.kotlinx.serialization.json)
    // Argon2id for the vault's passphrase (MIT-style licence)
    implementation(libs.bouncycastle.prov)
    // WebDAV accounts (OpenDrive): PROPFIND and MKCOL (Apache 2.0)
    implementation(libs.okhttp)

    testImplementation(kotlin("test"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    maxHeapSize = "3g"
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    // tools/lightcraft-interop/run.sh points this at a folder written by LightCraft's Rust code
    System.getenv("LIGHTCRAFT_INTEROP_DIR")?.let { environment("LIGHTCRAFT_INTEROP_DIR", it) }
}
