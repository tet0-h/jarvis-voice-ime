plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "dev.jarvis.ime"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.jarvis.ime"
        minSdk = 28
        targetSdk = 35
        versionCode = 19
        versionName = "0.9.5-private-ui"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { testImplementation("junit:junit:4.13.2") }
