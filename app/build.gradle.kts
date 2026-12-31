import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
}

android {
    namespace = "com.camnam.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.camnam.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    bundle {
        language {
            enableSplit = false // 100% offline EN/AR parity in Play AAB
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false // Android 16 / Play 16 KB ELF page-size compliance
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_DIRECT_FLAVOR", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_DIRECT_FLAVOR", "false")
        }
    }

    val devEd25519PublicKeyHex =
        "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    val ed25519HexPattern = Regex("^[0-9a-fA-F]{64}$")

    val releaseKeystorePath = System.getenv("CAMNAM_KEYSTORE_PATH")
    val releaseStorePass = System.getenv("CAMNAM_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("CAMNAM_KEY_ALIAS")
    val releaseKeyPass = System.getenv("CAMNAM_KEY_PASSWORD")
    val releaseEd25519PublicKeyHex = System.getenv("CAMNAM_ED25519_PUBLIC_KEY_HEX")?.trim()
    val isValidReleaseEd25519Key = !releaseEd25519PublicKeyHex.isNullOrBlank() &&
        ed25519HexPattern.matches(releaseEd25519PublicKeyHex) &&
        !releaseEd25519PublicKeyHex.equals(devEd25519PublicKeyHex, ignoreCase = true)

    gradle.taskGraph.whenReady {
        val hasReleasePackagingTask = allTasks.any { task ->
            val name = task.name
            name.contains("Release", ignoreCase = true) && (
                name.startsWith("assemble") ||
                    name.startsWith("bundle") ||
                    name.startsWith("package") ||
                    name.startsWith("sign")
                )
        }
        if (hasReleasePackagingTask) {
            val missing = buildList {
                if (releaseKeystorePath.isNullOrBlank()) add("CAMNAM_KEYSTORE_PATH")
                if (releaseStorePass.isNullOrBlank()) add("CAMNAM_KEYSTORE_PASSWORD")
                if (releaseKeyAlias.isNullOrBlank()) add("CAMNAM_KEY_ALIAS")
                if (releaseKeyPass.isNullOrBlank()) add("CAMNAM_KEY_PASSWORD")
            }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "FAIL-FAST SIGNING GUARD: Missing required release keystore env vars: " +
                        "${missing.joinToString(", ")}. Debug signing fallback is forbidden."
                )
            }
            if (!file(releaseKeystorePath!!).exists()) {
                throw GradleException(
                    "FAIL-FAST SIGNING GUARD: Keystore file not found at $releaseKeystorePath"
                )
            }
            if (releaseEd25519PublicKeyHex.isNullOrBlank()) {
                throw GradleException(
                    "FAIL-FAST ED25519 GUARD: Missing required CAMNAM_ED25519_PUBLIC_KEY_HEX env var. " +
                        "Release builds must embed a 64-hex-char production Ed25519 public key."
                )
            }
            if (!ed25519HexPattern.matches(releaseEd25519PublicKeyHex)) {
                throw GradleException(
                    "FAIL-FAST ED25519 GUARD: CAMNAM_ED25519_PUBLIC_KEY_HEX must be exactly 64 hex characters (32 bytes)."
                )
            }
            if (releaseEd25519PublicKeyHex.equals(devEd25519PublicKeyHex, ignoreCase = true)) {
                throw GradleException(
                    "FAIL-FAST ED25519 GUARD: CAMNAM_ED25519_PUBLIC_KEY_HEX must not be the RFC 8032 development test key."
                )
            }
        }
    }

    signingConfigs {
        create("release") {
            if (!releaseKeystorePath.isNullOrBlank()) {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
                enableV1Signing = false // minSdk 29 uses APK Signature Scheme v2/v3
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("String", "ED25519_PUBLIC_KEY_HEX", "\"$devEd25519PublicKeyHex\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            buildConfigField(
                "String",
                "ED25519_PUBLIC_KEY_HEX",
                if (isValidReleaseEd25519Key) "\"${releaseEd25519PublicKeyHex!!.lowercase()}\"" else "\"\"",
            )
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        error += setOf(
            "MissingTranslation",
            "ExtraTranslation",
            "ImpliedQuantity",
            "MissingQuantity",
            "StringFormatInvalid",
            "StringFormatMatches",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val directImplementation by configurations

    // Core & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Compose (Material 3, offline-only)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Hilt DI (KSP)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    // Storage & Cryptography (Android Keystore + Tink + DataStore + Biometric)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.tink.android)
    implementation(libs.androidx.biometric)

    // Media3 (offline local DataSource only)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)

    // Direct-flavor only (never added to main or play)
    directImplementation(libs.shizuku.api)
    directImplementation(libs.shizuku.provider)

    // Unit Tests
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Instrumented Tests
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
