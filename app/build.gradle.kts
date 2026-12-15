plugins {
    id("com.android.application")
}

android {
    namespace = "com.atuy.chromemobilecompat"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.atuy.chromemobilecompat"
        minSdk = 29
        targetSdk = 35
        versionCode = 48
        versionName = "0.6.2-intent-recovery"
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        create("ci") {
            storeFile = file("ci-debug.keystore")
            storePassword = "desktopchromeinit"
            keyAlias = "desktopchromeinit"
            keyPassword = "desktopchromeinit"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("ci")
        }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("io.github.libxposed:service:102.0.0")
}
