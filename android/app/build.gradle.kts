plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "in.zenvx.wasession"
    compileSdk = 35
    targetSdk = 35

    defaultConfig {
        applicationId = "in.zenvx.wasession"
        minSdk = 26
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        get("debug") {
            isMinifyEnabled = false
        }
        get("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        freeCompilerOptions = kotlinOptions.freeCompilerOptions.apply {
            inlineFunctionsAlwaysInline = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.lifecycle.lifecycle-runtime-ktx:2.6.1")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}