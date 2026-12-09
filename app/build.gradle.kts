plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

android {
    namespace = "dev.mobilecodex"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.mobilecodex"
        minSdk = 24
        // Deliberate: targetSdk >= 29 forbids exec of app-data files, which proot needs.
        targetSdk = 28
        // Every CI build gets a higher versionCode so it installs as an update.
        // MC_VERSION_CODE (CI, both channels: minutes since 2026-12-01 UTC + 1000) keeps rising across the tested
        // "latest" and the untested "dev" builds, so either installs over the other; local builds fall back to the run.
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        val vc = System.getenv("MC_VERSION_CODE")?.toIntOrNull() ?: (100 + run)
        versionCode = vc
        versionName = "0.$vc"
        ndk { abiFilters += "arm64-v8a" }
    }

    // Fixed release key (from CI secrets) so every build is signed identically.
    val ksPath = System.getenv("MC_KS_PATH")
    signingConfigs {
        if (ksPath != null && file(ksPath).exists()) {
            create("fixed") {
                storeFile = file(ksPath)
                storeType = "pkcs12"
                storePassword = System.getenv("MC_KS_PASS")
                keyAlias = "mc"
                keyPassword = System.getenv("MC_KS_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
            // iroh-ffi ships JNA desktop binaries inside the AAR that Android never loads.
            excludes += setOf(
                "/win32-x86-64/**", "/win32-x86/**",
                "/darwin-aarch64/**", "/darwin-x86-64/**", "/darwin/**",
                "/linux-x86-64/**", "/linux-aarch64/**", "/linux-arm/**",
            )
        }
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("com.github.termux.termux-app:terminal-view:v0.118.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Genie Link: iroh node on its own ALPN (mobilecodex/1). AAR minSdk 24 = ours.
    implementation("computer.iroh:iroh-android:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // JVM unit tests (RolloutParserTest): the real org.json, since android.jar only ships stubs
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
