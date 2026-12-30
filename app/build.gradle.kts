plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "co.rotulo.app"
    compileSdk = 34

    // Firma fija (clave de depuración propia del proyecto): así cada versión nueva se instala encima de la anterior
    // sin desinstalar, y se conservan los modelos de IA descargados y el avance guardado.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    defaultConfig {
        applicationId = "co.rotulo.app"
        minSdk = 29          // Android 10+: guardar en Galería sin pedir permiso de almacenamiento
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // Motor de voz nativo: solo para las arquitecturas que se publican
        externalNativeBuild { cmake { abiFilters("arm64-v8a") } }  // los teléfonos de 32 bits usan el motor del navegador
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Un APK por arquitectura: el motor de descargas y FFmpeg traen binarios nativos pesados
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }
    // yt-dlp/Python/FFmpeg se ejecutan como programas: deben quedar extraídos en nativeLibraryDir
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.core:core-ktx:1.13.1")          // FileProvider: entregar el archivo elegido en el explorador
    // yt-dlp + Python + FFmpeg nativos (la misma base de Seal)
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
}
