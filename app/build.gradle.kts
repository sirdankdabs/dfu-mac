import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: keystore.properties + signing/dfumac-release.p12 are committed on purpose,
// so every build (CI included) signs with the same key and APKs upgrade-install over each other.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.dfumac"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.dfumac"
        minSdk = 30
        targetSdk = 36
        versionCode = 8
        versionName = "1.0.7"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
