plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "de.zimmerkamera"
    compileSdk = 34
    defaultConfig {
        applicationId = "de.zimmerkamera"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.$versionCode"
        ndk { abiFilters += (System.getenv("ABIS") ?: "arm64-v8a,armeabi-v7a").split(",") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false; abortOnError = false }
}
dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.webrtc-sdk:android:125.6422.07")
    testImplementation("junit:junit:4.13.2")
}
