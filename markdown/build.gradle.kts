plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.hrm.markdown.renderer"
    compileSdk = 36
    defaultConfig { minSdk = 31 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions {
        jvmTarget = "21"
        // The libraries below are built with Kotlin 2.4
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
}

dependencies {
    // The same versions as in the published library
    api("io.github.huarangmeng:markdown-parser:1.6.3")
    api("io.github.huarangmeng:markdown-runtime:1.6.3")
    api("io.github.huarangmeng:latex-renderer:1.6.3")
    api("io.github.huarangmeng:codehighlight-parser:1.2.1")
    api("io.github.huarangmeng:codehighlight-render:1.2.1")
    api("io.github.huarangmeng:diagram-render:1.0.6")
    implementation("io.github.huarangmeng:latex-fonts-katex:1.6.3")
    implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
    implementation("org.jetbrains.compose.foundation:foundation:1.11.1")
    implementation("org.jetbrains.compose.material3:material3:1.10.0-alpha05")
    implementation("org.jetbrains.compose.ui:ui:1.11.1")
    implementation("org.jetbrains.compose.components:components-resources:1.11.1")
    implementation("io.coil-kt.coil3:coil-compose:3.5.0")
    implementation("io.coil-kt.coil3:coil-network-ktor3:3.5.0")
    implementation("io.ktor:ktor-client-android:3.5.0")
}
