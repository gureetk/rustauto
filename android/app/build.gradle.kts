import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "ca.gureet.rustauto"
    compileSdk = 36

    defaultConfig {
        applicationId = "ca.gureet.rustauto"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        // CI says which build it is, so an exported log does too.
        versionName = "0.1.0-" + providers.environmentVariable("RUSTAUTO_BUILD").orElse("local").get()
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Findings from before lint ran in CI are listed in the baseline, so
        // only new ones fail the build. See README.md for how to update it.
        baseline = file("lint-baseline.xml")
        warningsAsErrors = true
        disable += setOf(
            // These go off when someone else publishes a release, which would
            // break CI with no change here.
            "AndroidGradlePluginVersion",
            "GradleDependency",
            "NewerVersionAvailable",
            "OldTargetApi",
            // Style only: suggests a Kotlin shorthand for calls that work.
            "UseKtx",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val skipRustBuild = providers.gradleProperty("skipRustBuild")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

// Default to arm64-v8a; pass -PrustTargets=arm64-v8a,x86_64 (or x86_64) for emulators.
val rustTargets = providers.gradleProperty("rustTargets")
    .orElse("arm64-v8a")

val buildRustJni = tasks.register<Exec>("buildRustJni") {
    group = "build"
    description = "Builds crates/aap-jni into app/src/main/jniLibs using cargo-ndk."
    onlyIf { !skipRustBuild.get() }

    workingDir = rootProject.projectDir
    val abis = rustTargets.get()
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val cmd = mutableListOf("cargo", "ndk")
    for (abi in abis) {
        cmd.add("-t")
        cmd.add(abi)
    }
    cmd.addAll(
        listOf(
            "-o",
            "app/src/main/jniLibs",
            "build",
            "--release",
            "-p",
            "aap-jni",
            "--manifest-path",
            "../Cargo.toml",
        ),
    )
    commandLine(cmd)
}

// Run cargo-ndk before packaging native libraries, while keeping JVM unit tests
// independent of the Android NDK.
tasks.matching { task ->
    task.name.startsWith("merge") && task.name.endsWith("JniLibFolders")
}.configureEach {
    dependsOn(buildRustJni)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    // Host side of the Car App Library: AIDL stubs and model classes for the
    // CarAppService host spike (carhost/).
    implementation(libs.androidx.car.app)
    // MediaBrowserCompat, for browsing and searching media apps on the car
    // screen as Android Auto does (the platform MediaBrowser has no search).
    implementation(libs.androidx.media)
    testImplementation(libs.junit)
}
