plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciVersionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.fireime.server"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fireime.server"
        minSdk = 26
        targetSdk = 35
        versionCode = ciVersionCode
        versionName = "0.1.$ciVersionCode"
    }

    signingConfigs {
        create("ci") {
            // Private key from CI secrets if present, otherwise the shared debug key committed
            // in the repo (keeps signatures stable across CI builds so updates install in place).
            val ks = System.getenv("FIREIME_KEYSTORE")
            storeType = "pkcs12"
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("FIREIME_KS_PASS")
                keyAlias = System.getenv("FIREIME_KEY_ALIAS") ?: "fireime"
                keyPassword = System.getenv("FIREIME_KS_PASS")
            } else {
                storeFile = rootProject.file("debug.p12")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("ci")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources { excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**") }
        // fireimed is an executable shipped as lib*.so: it must be extracted to disk to be run.
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    implementation(project(":protocol"))
}
