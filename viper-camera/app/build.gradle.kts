plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.viper.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.viper.camera"
        // Android 9: first release with the external (USB) camera HAL level in Camera2,
        // and the release that ties USB video-class access to the CAMERA permission.
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk {
            // Phones and tablets that could sit in the headset. x86 builds only matter for emulators.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so a release build can be sideloaded straight away.
            // Replace with your own keystore if you distribute it.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // USB Video Class access over the Android USB Host API (libusb + libuvc + libjpeg-turbo).
    // Only its low-level UVCCamera / USBMonitor classes are used: frames go straight from the
    // native decoder into this app's own GL texture, with no extra renderer in between.
    implementation("com.herohan:UVCAndroid:1.0.13")

    testImplementation("junit:junit:4.13.2")
}
