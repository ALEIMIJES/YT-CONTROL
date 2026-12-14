plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.ytlockcontrols"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.ytlockcontrols"
        minSdk = 26
        targetSdk = 34
        // En GitHub Actions sube solo en cada compilacion; asi cada APK se instala como actualizacion.
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1) + 100
        versionName = "5.0"
    }

    // Firma fija: todas las compilaciones usan la misma llave, por lo que Android las acepta como actualizacion.
    signingConfigs {
        create("shared") {
            storeFile = file("ytlock.keystore")
            storePassword = "ytlock2026"
            keyAlias = "ytlock"
            keyPassword = "ytlock2026"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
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
