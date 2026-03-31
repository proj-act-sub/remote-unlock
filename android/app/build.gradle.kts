plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    // FIX (round 1): namespace must match the root source package so .MainActivity /
    // .RemoteUnlockApp resolve correctly in the compiled manifest.
    namespace   = "com.remoteunlock"
    compileSdk  = 36

    defaultConfig {
        applicationId   = "com.remoteunlock.android"
        // FIX (round 3): was 31. KeyManager.generateKey() calls
        //   setAlgorithmParameterSpec(NamedParameterSpec.X25519)
        // java.security.spec.NamedParameterSpec was added to the Android SDK in API 33
        // (Android 13), NOT API 31. On API 31/32 the class is absent at runtime, so the
        // JVM throws NoClassDefFoundError when loading KeyManager — which happens inside
        // Application.onCreate() — killing the process before any UI appears.
        // KeyProperties.PURPOSE_AGREE_KEY (API 31) and NamedParameterSpec (API 33) are
        // both required; the higher requirement wins: minSdk must be 33.
        minSdk          = 33
        targetSdk       = 36
        versionCode     = 1
        versionName     = "2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled   = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.appcompat)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.prev)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.biometric)

    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.mlkit.barcode)
    implementation(libs.bouncycastle)

    implementation(libs.datastore)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
}
