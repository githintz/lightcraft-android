plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // the shared storage library (lightcraft-cloud) is plain JVM Kotlin
    alias(libs.plugins.kotlin.jvm) apply false
}
