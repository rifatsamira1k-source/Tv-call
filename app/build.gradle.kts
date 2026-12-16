plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.tvcall"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.tvcall"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
dependencies {
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
}
