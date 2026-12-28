plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  id("org.jetbrains.kotlin.plugin.serialization")
}

android {
  namespace = "ai.neurint.agent"
  compileSdk = 36
  ndkVersion = "27.2.12479018" // also strips the libraries
  defaultConfig {
    applicationId = "ai.neurint.agent"
    minSdk = 35
    targetSdk = 36
    versionCode = 4
    versionName = "0.4"
    ndk { abiFilters += "arm64-v8a" }
  }
  buildTypes {
    release {
      // Compiled and shrunk by R8: smaller, starts faster and scrolls more smoothly than a debug build.
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
  kotlinOptions {
    jvmTarget = "21"
    freeCompilerArgs += "-Xskip-metadata-version-check" // the Markdown library is built with Kotlin 2.4
  }
  testOptions { unitTests.isIncludeAndroidResources = true; unitTests.all { it.maxParallelForks = 3 } }
  buildFeatures { compose = true }
  // Libraries lying in jniLibs are used only when asked for; otherwise :smollm compiles them.
  if (!project.hasProperty("prebuiltNative")) sourceSets["main"].jniLibs.setSrcDirs(emptyList<String>())
  packaging { jniLibs.useLegacyPackaging = true }
}

dependencies {
  implementation(project(":smollm"))
  implementation(project(":markdown"))
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.ui)
  implementation(libs.androidx.material3)
  implementation(libs.material.icon.extended)
  implementation(libs.kotlinx.serialization.json)
  implementation("androidx.profileinstaller:profileinstaller:1.4.1")
  implementation("org.jsoup:jsoup:1.21.2")
  testImplementation(libs.junit)
  testImplementation(libs.robolectric)
  testImplementation(platform(libs.androidx.compose.bom))
  testImplementation(libs.androidx.ui.test.junit4)
  debugImplementation(libs.androidx.ui.test.manifest)
}

// Tests with real models run again when another model is chosen.
tasks.withType<Test>().configureEach { for (name in listOf("REAL_MODEL", "REAL_MODEL2", "REAL_VISION", "REAL_WEB", "BENCH_MODEL", "BENCH_ONLY")) inputs.property(name, providers.environmentVariable(name).orElse("")) }
