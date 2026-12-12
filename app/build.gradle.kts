plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.pulsemix.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.pulsemix.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "1.4"

        // youtubedl-android embarque Python + ffmpeg en binaires natifs.
        // On ne livre que l'ABI arm64-v8a (tous les téléphones ~2017+) pour
        // garder un APK raisonnable (~40 Mo au lieu de ~120 Mo).
        // Ajouter "armeabi-v7a" ici si un vieil appareil 32 bits est visé.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Clé de signature partagée, committée dans le dépôt : tous les builds
    // (debug comme release, quelle que soit la machine) ont la même signature,
    // donc un nouvel APK met toujours à jour l'app installée au lieu d'entrer
    // en conflit avec elle. Ne pas publier cette app sur un store avec cette
    // clé (elle est publique par construction).
    signingConfigs {
        create("shared") {
            storeFile = rootProject.file("keystore/pulsemix.jks")
            storePassword = "pulsemix"
            keyAlias = "pulsemix"
            keyPassword = "pulsemix"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests {
            // Banc d'essai du lecteur (Robolectric) : le vrai ExoPlayer a
            // besoin du manifeste et des ressources de l'appli.
            isIncludeAndroidResources = true
        }
    }
    packaging {
        jniLibs {
            // Requis par youtubedl-android : ses binaires (python, ffmpeg)
            // sont livrés comme des .so et doivent être extraits sur disque
            // pour pouvoir être exécutés.
            useLegacyPackaging = true
            // ffmpeg de bytedeco (WMA) : filtres, périphériques, images et
            // exécutables inutiles — ~12 Mo de moins
            excludes += listOf(
                "**/libavfilter.so", "**/libjniavfilter.so",
                "**/libavdevice.so", "**/libjniavdevice.so",
                "**/libswscale.so", "**/libjniswscale.so",
                "**/libpostproc.so", "**/libjnipostproc.so",
                "lib/*/ffmpeg", "lib/*/ffprobe"
            )
        }
        resources {
            // Jars bytedeco : configs GraalVM, poms et module-info en double
            // d'un jar à l'autre
            excludes += listOf(
                "META-INF/native-image/**",
                "META-INF/maven/**",
                "META-INF/versions/9/module-info.class"
            )
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")

    // Tests unitaires (JVM) des fonctions pures : moteur de mix, empreintes
    testImplementation("junit:junit:4.13.2")
    // org.json réel pour la JVM : les stubs d'android.jar lèvent à l'appel,
    // or le round-trip de PlaybackState (PlaybackStateStoreTest) en a besoin
    testImplementation("org.json:json:20231013")
    // Banc d'essai des transitions : le VRAI ExoPlayer (les deux platines de
    // PlayerCore) tourne en JVM, sur une sortie audio simulée en temps réel
    // (voir player/bench). C'est le seul test qui voit ce que les fausses
    // platines de DeckEngineTest ne modélisent pas.
    testImplementation("org.robolectric:robolectric:4.13")

    // Import depuis YouTube / SoundCloud / Bandcamp… : yt-dlp embarqué
    // (fork maintenu par le dev de Seal, publié sur Maven Central).
    // ffmpeg est nécessaire pour l'extraction/conversion audio (-x).
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")

    // Lecture NATIVE des WMA : ffmpeg compilé pour Android (bytedeco,
    // JavaCPP). Seuls avformat/avcodec/swresample servent (voir packaging).
    implementation("org.bytedeco:javacpp:1.5.12")
    implementation("org.bytedeco:javacpp:1.5.12:android-arm64")
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12")
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12:android-arm64")
    // Tests du décodeur WMA sur la JVM du poste / de la CI
    testImplementation("org.bytedeco:javacpp:1.5.12:linux-x86_64")
    testImplementation("org.bytedeco:ffmpeg:7.1.1-1.5.12:linux-x86_64")
}
