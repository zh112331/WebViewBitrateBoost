plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.vbb.webviewbitrateboost"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.vbb.webviewbitrateboost"
        minSdk = 28
        targetSdk = 36
        versionCode = 421
        versionName = "4.2.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // Release signing is driven entirely by environment variables so the same keystore
        // (and therefore the same certificate) is used for local builds and CI. Never commit
        // the keystore itself; supply it through secrets or a local file outside the repo.
        //
        //   BILIPURE_KEYSTORE_PATH       absolute path to the .p12/.jks
        //   BILIPURE_KEYSTORE_PASSWORD   store password
        //   BILIPURE_KEY_ALIAS           key alias (default: bilipure)
        //   BILIPURE_KEY_PASSWORD        key password (default: store password)
        create("release") {
            val ksPath = System.getenv("BILIPURE_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("BILIPURE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("BILIPURE_KEY_ALIAS") ?: "bilipure"
                keyPassword = System.getenv("BILIPURE_KEY_PASSWORD")
                    ?: System.getenv("BILIPURE_KEYSTORE_PASSWORD")
            }
            // v1 is unnecessary at minSdk 28; v2+v3 keeps modern devices happy while
            // staying installable on everything this module supports.
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Fall back to the debug key when no release keystore is supplied, so a bare
            // `gradle assembleRelease` still produces something installable.
            signingConfig = if (!System.getenv("BILIPURE_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("androidx.webkit:webkit:1.18.0")
}
