import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Clé de signature : keystore.properties à la racine (jamais dans git).
val keystoreFile = rootProject.file("keystore.properties")
val keystore = Properties().apply { if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) } }

android {
    namespace = "fr.maythayus.horsreseau"
    compileSdk = 36

    defaultConfig {
        applicationId = "fr.maythayus.horsreseau"
        // Android 5.0 (2014) : premier Android capable d'émettre en BLE (mode périphérique).
        minSdk = 21
        targetSdk = 36
        versionCode = 5
        versionName = "0.1.4"
    }

    signingConfigs {
        if (keystoreFile.exists()) create("release") {
            storeFile = file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            if (keystoreFile.exists()) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // BouncyCastle utilise des API Java 8 absentes des vieux Android : on les rétro-porte.
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Pur Java : X25519, ML-KEM (post-quantique), ChaCha20-Poly1305, HKDF-SHA-512 sur tous les Android.
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
}
