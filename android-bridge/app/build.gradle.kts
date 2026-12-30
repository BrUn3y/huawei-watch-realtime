plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.brun3y.hrbridge"
    compileSdk = 35 // RootEncoder 2.8.2 requiere 35+; targetSdk sigue en 34

    defaultConfig {
        applicationId = "com.brun3y.hrbridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 9
        versionName = "1.3.3"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Cliente WebSocket.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Escáner QR para configurar la URL del servidor desde el dashboard.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // Video en vivo WebRTC (solo video, sin audio). OJO: el artefacto
    // clásico org.webrtc:google-webrtc ya NO existe en Maven Central (vivía
    // en Bintray/JCenter, apagado en 2021; verificado 2026-12-29 contra
    // repo1.maven.org: 404), así que con google()+mavenCentral() no
    // resolvería y el build de GitHub Actions fallaría. Se usa el fork
    // mantenido de Stream en Maven Central, que conserva el paquete
    // org.webrtc.* y la misma API (PeerConnection, Camera2Capturer…).
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    // Instagram Live por RTMPS (RootEncoder, Apache-2.0, vía JitPack):
    // cámara Camera2 + H.264 + AAC silencioso + filtros OpenGL para el
    // overlay BPM/zona/gráfica. Sin audio de micrófono.
    implementation("com.github.pedroSG94.RootEncoder:library:2.8.2")
}
