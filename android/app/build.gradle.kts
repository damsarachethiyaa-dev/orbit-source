plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
}

android {
  namespace = "dev.chethiya.orbit"
  compileSdk = 34

  defaultConfig {
    applicationId = "dev.chethiya.orbit"
    minSdk = 24
    targetSdk = 34
    versionCode = 135
    versionName = "1.0.35"
    // Only for measuring on a device: -Porbit.devtools=true. Never set for a published build.
    // Optional shared AI server (see server/ai-proxy). Empty means users add their own Gemini key.
    buildConfigField("String", "AI_PROXY_URL", "\"" + (providers.environmentVariable("ORBIT_AI_PROXY").orNull ?: "") + "\"")
    buildConfigField("boolean", "DEVTOOLS", (project.findProperty("orbit.devtools") == "true").toString())

    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }
  }

  signingConfigs {
    create("release") {
      val keystorePath = providers.environmentVariable("ORBIT_KEYSTORE").orNull
      if (!keystorePath.isNullOrBlank()) {
        storeFile = file(keystorePath)
        storePassword = providers.environmentVariable("ORBIT_KEYSTORE_PASSWORD").orNull
        keyAlias = providers.environmentVariable("ORBIT_KEY_ALIAS").orNull
        keyPassword = providers.environmentVariable("ORBIT_KEY_PASSWORD").orNull
      }
      enableV1Signing = true
      enableV2Signing = true
      enableV3Signing = true
    }
  }

  buildTypes {
    debug {
      // Use the Android debug key so a source checkout builds without release secrets.
      applicationIdSuffix = ".review"
      versionNameSuffix = "-review"
      // Test builds also run on the x86_64 Android emulator; the release APK stays ARM-only and small.
      ndk { abiFilters += "x86_64" }
    }
    release {
      isMinifyEnabled = false
      if (!providers.environmentVariable("ORBIT_KEYSTORE").orNull.isNullOrBlank()) {
        signingConfig = signingConfigs.getByName("release")
      }
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlinOptions {
    jvmTarget = "17"
  }

  buildFeatures {
    compose = false
    buildConfig = true
  }

  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
  implementation(libs.androidx.activity.ktx)
  implementation(libs.androidx.webkit)
  implementation(libs.youtubedl.library)
  implementation(libs.youtubedl.ffmpeg)
  implementation(libs.androidx.biometric)
  implementation(libs.media3.exoplayer)
  implementation(libs.media3.ui)
  implementation(libs.media3.transformer)
  implementation(libs.media3.effect)
  // Recognises what is in a photo, and text in it, on the phone (models are inside the app).
  implementation("com.google.mlkit:image-labeling:17.0.9")
  implementation("com.google.mlkit:text-recognition:16.0.1")
  testImplementation(libs.junit)
  testImplementation("org.json:json:20231013")
}
