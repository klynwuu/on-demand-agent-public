plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.r1reborn.agent0"
    // Only platforms;android-34 is installed on the build Mac.
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.r1reborn.agent0"
        // The R1 runs LineageOS 21 GSI (Android 14).
        minSdk = 33
        targetSdk = 34
        versionCode = 11
        versionName = "0.5.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Local installs only: the debug key signs everything.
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        checkDependencies = false
        // The app is side-loaded onto one device and never published.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

dependencies {
    val camerax = "1.4.2"
    implementation("androidx.activity:activity:1.9.3")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    testImplementation("junit:junit:4.13.2")
    // android.jar only ships org.json stubs; the JVM tests need the real thing.
    testImplementation("org.json:json:20240303")
}
