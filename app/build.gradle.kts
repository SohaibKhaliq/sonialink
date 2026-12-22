plugins {
    id("com.android.application")
}

// Release builds pass the real version from CI, e.g.
//   gradle assembleRelease -PversionName=1.0.15 -PversionCode=15
// so the in-app update check compares against the true installed
// version. Local builds keep the defaults below.
val appVersionName = providers.gradleProperty("versionName").orNull ?: "1.0"
val appVersionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: 1

android {
    namespace = "com.zentacode.sonialink"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zentacode.sonialink"
        minSdk = 30
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_PATH")
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("KEYSTORE_PATH") != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
