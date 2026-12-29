plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The watch app must have the phone app's applicationId and signing key, or the
// two cannot message each other. Signing is read the same way as in :app.
fun releaseSigningValue(name: String): String? =
    providers.gradleProperty(name).orElse(providers.environmentVariable(name)).orNull

android {
    namespace = "guru.liquid.embysonic.wear"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "guru.liquid.embysonic"
        minSdk = 30
        targetSdk = 36
        // Play needs every bundle in a release to have its own version code, so
        // the watch counts in its own range, above anything the phone will reach.
        versionCode = 1000001
        versionName = "1.1.0"
    }

    signingConfigs {
        create("release") {
            val storeFilePath = releaseSigningValue("LIQUIDWAVE_RELEASE_STORE_FILE")
            if (!storeFilePath.isNullOrBlank()) {
                val resolvedStore = file(storeFilePath)
                if (!resolvedStore.exists()) {
                    throw GradleException(
                        "LIQUIDWAVE_RELEASE_STORE_FILE points at $resolvedStore, which does " +
                            "not exist. Fix the path in ~/.gradle/gradle.properties.",
                    )
                }
                // A half-configured release key is worse than none: it would fail
                // deep inside the signing task, or silently fall through.
                val missing = listOf(
                    "LIQUIDWAVE_RELEASE_STORE_PASSWORD",
                    "LIQUIDWAVE_RELEASE_KEY_ALIAS",
                    "LIQUIDWAVE_RELEASE_KEY_PASSWORD",
                ).filter { releaseSigningValue(it).isNullOrBlank() }
                if (missing.isNotEmpty()) {
                    throw GradleException(
                        "LIQUIDWAVE_RELEASE_STORE_FILE is set but ${missing.joinToString(", ")} " +
                            "${if (missing.size == 1) "is" else "are"} missing. Set all four in " +
                            "~/.gradle/gradle.properties, or none of them for a debug-signed build.",
                    )
                }
                storeFile = resolvedStore
                storePassword = releaseSigningValue("LIQUIDWAVE_RELEASE_STORE_PASSWORD")
                keyAlias = releaseSigningValue("LIQUIDWAVE_RELEASE_KEY_ALIAS")
                keyPassword = releaseSigningValue("LIQUIDWAVE_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
                ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.foundation)
    implementation(libs.play.services.wearable)
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.material3)
    implementation(libs.androidx.core.ktx)
    implementation(libs.wear.ongoing)
    implementation(libs.guava)
    constraints {
        implementation(libs.androidx.fragment) {
            because("play-services brings in 1.1.0, which Play reports as outdated")
        }
    }
}
