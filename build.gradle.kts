plugins {
    id("com.android.application") version "8.4.0" apply true
    id("org.jetbrains.kotlin.android") version "1.9.22" apply true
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
        // keepBackup=false // handled in manifest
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
            // inline funcs for small bundle
            inlineFunctionsAlwaysInline = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.11.0")
    // nodejs-mobile library - version verified at build time
    // implementation("com.janeasystems.nodejs:nodejs-mobile:22.+") 
    // For now, placeholder; the real aar is published to Maven Central under a specific group
    implementation("androidx.lifecycle.lifecycle-runtime-ktx:2.6.1")
    implementation("androidx.databinding:binding-runtime:8.1.2") // if using Compose/DataBinding
    // AndroidX Security library for encrypted shared preferences
    implementation("androidx.security:security-crypto:1.1.0")
    // OkHttp for HTTP interactions
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}