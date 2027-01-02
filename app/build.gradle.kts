import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties().apply {
  val f = rootProject.file("local.properties")
  if (f.exists()) f.inputStream().use(::load)
}

android {
  namespace = "com.keyfall.app"
  compileSdk = 36
  ndkVersion = "27.2.12479018"
  defaultConfig {
    applicationId = "com.keyfall.app"
    minSdk = 26
    targetSdk = 36
    versionCode = 7
    versionName = "3.0.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }
    externalNativeBuild {
      cmake {
        arguments += listOf(
          "-DANDROID_STL=c++_shared",
          "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
        )
        cFlags += listOf("-O3")
        cppFlags += listOf("-O3", "-std=c++17")
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "4.0.3"
    }
  }

  signingConfigs {
    create("release") {
      val ksFile = rootProject.file("keyfall-release.jks")
      if (ksFile.exists()) {
        storeFile = ksFile
        storePassword = localProps.getProperty("KEYFALL_STORE_PASSWORD") ?: System.getenv("KEYFALL_STORE_PASSWORD") ?: ""
        keyAlias = localProps.getProperty("KEYFALL_KEY_ALIAS") ?: "keyfall"
        keyPassword = localProps.getProperty("KEYFALL_KEY_PASSWORD") ?: System.getenv("KEYFALL_KEY_PASSWORD") ?: ""
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      signingConfig = signingConfigs.getByName("release")
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    aidl = false
    buildConfig = true
    shaders = false
    prefab = true
  }

  packaging {
    jniLibs {
      useLegacyPackaging = false
    }
    resources {
      excludes += setOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "META-INF/*.version",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "DebugProbesKt.bin",
        "**/DebugProbesKt.bin",
      )
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

dependencies {
  implementation(project(":shared"))

  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // Serialization
  implementation(libs.kotlinx.serialization.json)

  // Media3 ExoPlayer
  implementation(libs.androidx.media3.exoplayer)

  // Keyfall v2.0: 16 KB aligned graphics-path, Oboe Low-Latency, ONNX Runtime (CPU INT8), primitive collections
  implementation(libs.androidx.graphics.path)
  implementation(libs.google.oboe)
  implementation(libs.onnxruntime.android)
  implementation(libs.androidx.collection)
}
