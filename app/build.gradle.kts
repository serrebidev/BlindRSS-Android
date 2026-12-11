plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
android {
    namespace = "org.blindrss.android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "org.blindrss.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 34
        versionName = "0.18.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // GitHub runners: the owner key sits outside ~/.android, so the release workflow names it.
    signingConfigs { getByName("debug") { System.getenv("ANDROID_RELEASE_KEYSTORE")?.let { storeFile = file(it) } } }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
    // yt-dlp's Python, FFmpeg and QuickJS run as executables from the native library folder, so it must be extracted.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/*.zip.so" } } // the .zip.so files are archives, not ELF
    testOptions { unitTests.isIncludeAndroidResources = true } // ArchiveRoomTest runs Room on Robolectric
}
dependencies {
    val composeBom = platform("androidx.compose:compose-bom-alpha:+")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:+")
    implementation("androidx.activity:activity-compose:+")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:+")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:+")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:+")
    implementation("androidx.room:room-runtime:+")
    implementation("androidx.room:room-ktx:+")
    ksp("androidx.room:room-compiler:+")
    implementation("androidx.work:work-runtime-ktx:+")
    implementation("com.google.android.gms:play-services-cast-framework:+")
    implementation("androidx.media3:media3-exoplayer:+")
    implementation("androidx.media3:media3-session:+")
    implementation("androidx.media3:media3-ui:+")
    implementation("androidx.datastore:datastore-preferences:+")
    implementation("com.squareup.okhttp3:okhttp:+")
    implementation("org.jsoup:jsoup:+")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:+")
    implementation(project(":ytdl"))
    testImplementation("junit:junit:+")
    testImplementation("org.json:json:+") // real org.json; android.jar ships stubs
    testImplementation("org.robolectric:robolectric:+") // Room in-memory tests on the JVM (ArchiveRoomTest)
    androidTestImplementation("androidx.test.ext:junit:+")
    androidTestImplementation("androidx.test.espresso:espresso-core:+")
}
