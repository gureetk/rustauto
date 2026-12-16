buildscript {
    dependencies {
        // Pin AGP 9's built-in Kotlin support to current stable Kotlin 2.5.0.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
}
