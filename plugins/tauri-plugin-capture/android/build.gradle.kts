import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tauri.capture"
    compileSdk = 36

    defaultConfig {
        minSdk = 24

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // T8 S8: on-device benchmark (src/androidTest). Runner + JUnit glue
    // only; the bench itself uses org.json (on-device) and raw ORT APIs.
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    // D2/D3: ONNX Runtime 1.32.0 (MIT) as the single neural engine,
    // CPU only (no NNAPI: D1). Switchable with the `entropia.neural`
    // Gradle property (default true): when "false" the dependency is
    // compileOnly, so the app builds and runs without ORT and every
    // neural path reports unavailable (the app behaves as today).
    // AAR sha256 (whole file):
    // 8e8dbb412ed4939675a157702f0c1e3621b436a645af7f7244536ac20bfad628
    val neuralEnabled = providers.gradleProperty("entropia.neural").orElse("true").get() != "false"
    if (neuralEnabled) {
        implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    } else {
        compileOnly("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    }
    // JVM unit tests: the desktop jar (same `ai.onnxruntime` API, with
    // Linux natives) makes real inference possible on the test classpath.
    // The Android AAR ships the same `ai.onnxruntime.*` classes, so it is
    // excluded from every unit-test RUNTIME classpath: without the
    // exclusion the classloader could pick the AAR classes (which load
    // the Android native library and fail on the JVM).
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("androidx.core:core-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation(project(":tauri-android"))
}

// See above: keep only the desktop ORT jar (with Linux natives) on the
// unit-test runtime classpath; the Android AAR classes stay for main
// compilation but must not load on the JVM.
configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        exclude(mapOf("group" to "com.microsoft.onnxruntime", "module" to "onnxruntime-android"))
    }
}
