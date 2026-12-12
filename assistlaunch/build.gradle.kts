import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// Release signing comes ONLY from the environment (CI: GitHub secrets). Nothing secret lives in the repo.
val ksPath: String? = providers.environmentVariable("AL_KEYSTORE_PATH").orNull
val ksPass: String? = providers.environmentVariable("AL_KEYSTORE_PASSWORD").orNull
val ksAlias: String? = providers.environmentVariable("AL_KEY_ALIAS").orNull
val ksKeyPass: String? = providers.environmentVariable("AL_KEY_PASSWORD").orNull
val hasSigning = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank()

// Monotonic versionCode: the CI run number, so every build installs over the previous one.
val runNumber: Int = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 1

android {
    namespace = "com.fire17.assistlaunch"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    defaultConfig {
        applicationId = "com.fire17.assistlaunch"
        minSdk = 30
        targetSdk = 35
        versionCode = runNumber
        versionName = "1.0.$runNumber"
        // Genie Link: iroh-android ships a native lib; the phone (Fold6) is arm64.
        ndk { abiFilters += "arm64-v8a" }
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
            // REQUIRED (genie-link-apk skill): iroh-ffi ships JNA desktop binaries inside the AAR.
            excludes += setOf(
                "/win32-x86-64/**", "/win32-x86/**",
                "/darwin-aarch64/**", "/darwin-x86-64/**", "/darwin/**",
                "/linux-x86-64/**", "/linux-aarch64/**", "/linux-arm/**",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                keyAlias = ksAlias ?: "assistlaunch"
                keyPassword = ksKeyPass ?: ksPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    // Keep the build workflow lean: lint runs only in the separate test workflow.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("computer.iroh:iroh-android:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
