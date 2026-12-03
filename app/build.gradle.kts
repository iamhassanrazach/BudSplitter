plugins {
    alias(libs.plugins.android.application)
}

android {
    // The app's unique ID on Google Play. It can never be changed after the
    // first upload, and Google rejects IDs that start with "com.example".
    namespace = "io.github.iamhassanrazach.babyaware"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.iamhassanrazach.babyaware"
        minSdk = 26
        targetSdk = 36          // Google Play requires 36 for new apps since 31 Aug 2026
        versionCode = 2
        versionName = "1.1"

        // Required by Oboe to prevent the [CXX1212] error
        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures {
        prefab = true           // lets CMake find the Oboe library
    }
}

dependencies {
    // Low-latency audio (microphone in, earbuds out)
    implementation("com.google.oboe:oboe:1.9.3")
    // Google Play purchases (the one-time Premium unlock)
    implementation("com.android.billingclient:billing:9.1.0")
}
