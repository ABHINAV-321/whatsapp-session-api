plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun envOrEmpty(name: String): String = System.getenv(name) ?: ""
fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val keystorePath = envOrEmpty("ANDROID_KEYSTORE_PATH")

android {
    namespace = "in.zenvx.wasession"
    compileSdk = 35
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "in.zenvx.wasession"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        buildConfigField("String", "SUPABASE_URL", quoted(envOrEmpty("SUPABASE_URL").ifEmpty { "https://baebcopkarcbysnurnjj.supabase.co" }))
        buildConfigField("String", "SUPABASE_ANON_KEY", quoted(envOrEmpty("SUPABASE_ANON_KEY").ifEmpty { "sb_publishable_rGShODq2tjrIBsE-OGsqmQ_Qh4t4yg1" }))
        buildConfigField("String", "TURNSTILE_SITE_KEY", quoted(envOrEmpty("TURNSTILE_SITE_KEY").ifEmpty { "0x4AAAAAAGl9Uf0jCdeGKZeV" }))
        buildConfigField("String", "TURNSTILE_HOSTNAME", quoted(envOrEmpty("TURNSTILE_HOSTNAME").ifEmpty { "app.bdap.surf" }))
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    signingConfigs {
        if (keystorePath.isNotEmpty()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = envOrEmpty("KEYSTORE_PASSWORD")
                keyAlias = envOrEmpty("KEY_ALIAS")
                keyPassword = envOrEmpty("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            // Worker JS ships as assets/nodejs-project/** (extracted on device).
            assets.srcDirs("src/main/assets", "../../nodejs-assets")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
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

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
}

// Self-contained libnode fetch so any CI that only runs assembleDebug works
// (pinned digidem Node 24, SHA-256 verified by the script).
val fetchNodejsMobile = tasks.register<Exec>("fetchNodejsMobile") {
    workingDir = rootProject.projectDir
    commandLine("sh", "scripts/fetch-nodejs-mobile.sh")
    onlyIf {
        !file("src/main/jniLibs/arm64-v8a/libnode.so").exists() ||
            !file("src/main/jniLibs/armeabi-v7a/libnode.so").exists() ||
            !file("src/main/jniLibs/arm64-v8a/libc++_shared.so").exists() ||
            !file("src/main/jniLibs/armeabi-v7a/libc++_shared.so").exists()
    }
}
tasks.named("preBuild") { dependsOn(fetchNodejsMobile) }
