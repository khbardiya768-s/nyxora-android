plugins {
    id("com.android.application")
}

android {
    namespace = "com.nyxora.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nyxora.player"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
