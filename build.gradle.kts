// Top-level build file for OpenMDM Android

// AGP 9 compiles Kotlin itself (built-in Kotlin) against the Kotlin Gradle
// plugin on this classpath; declaring it here picks the catalog's version
// instead of the older one AGP depends on.
buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
        classpath(libs.ksp.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.maven.publish) apply false
}
