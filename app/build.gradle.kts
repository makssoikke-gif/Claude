plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.roomscan"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.roomscan"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"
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
    implementation("com.google.ar:core:1.46.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
    testImplementation("junit:junit:4.13.2")
}
