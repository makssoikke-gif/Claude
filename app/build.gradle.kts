plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.xszvideo"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.xszvideo"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        getByName("debug") {
            System.getenv("KEYSTORE")?.let { storeFile = file(it) }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "onnx" }
    // библиотеки Hexagon должны лежать на диске распакованными
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    // библиотеки Qualcomm той же версии, на которой модели проверяются в CI (tools/npu_check.py)
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
}
