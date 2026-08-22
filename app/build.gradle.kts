plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.digitcalltrainer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.digitcalltrainer"
        minSdk = 23
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

