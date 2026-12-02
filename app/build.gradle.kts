plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.FajardoTV"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.FajardoTV"
        minSdk = 23
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // R8/optimizacion desactivados a proposito: con AGP 9.5.1 la configuracion
            // actual de optimization genera un dex invalido (errores de acceso a clases
            // Kotlin al arrancar). Para el APK de demo priorizamos estabilidad.
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("com.googlecode.soundlibs:jlayer:1.0.1.4") { exclude(group = "junit") }
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    // Formatos adicionales: DASH, SmoothStreaming y RTSP (ademas de HLS y TS progresivo)
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.3.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    // Decodificadores de audio por software (MP2, MP3, AC3, E-AC3, DTS, TrueHD, FLAC, Opus...)
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.3.1+2")
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}