plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Numero di versione: GitHub lo aumenta da solo a ogni compilazione
val numeroVersione = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "app.drivepal"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.drivepal"
        minSdk = 26          // Android 8 o successivo
        targetSdk = 34
        versionCode = numeroVersione
        versionName = "1.$numeroVersione"
    }

    // Firma sempre con la stessa chiave: così ogni nuova versione
    // si installa sopra la precedente senza doverla disinstallare
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
