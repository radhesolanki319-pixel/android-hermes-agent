// Android Hermes Agent — app module.
//
// ⚠️ NAAM / PACKAGE: FINAL_PLAN §1 — app ka naam aur package USER baad me tay
// karega. Badalna asaan rakha hai: sirf neeche wale `namespace` aur
// `applicationId` ek saath badalne hain, aur Kotlin files ke `package`
// wale pehle line ko usi naye naam se badalna hai. Iske alaava kahin
// naam hardcode nahi hai.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.hermes.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hermes.agent"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        // Pakki chaabi: har CI build ki signature ek jaisi rahegi,
        // taaki naya APK purane ke upar bina hataye install ho jaye
        // aur app ka data (key/settings) bacha rahe.
        getByName("debug") {
            storeFile = file("hermes-debug.keystore")
            storePassword = "hermesagent"
            keyAlias = "hermes"
            keyPassword = "hermesagent"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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
}

dependencies {
    // Android neev
    implementation("androidx.core:core-ktx:1.12.0") // CLAUDE_CODE_PLAN Step 1

    // Coroutines (CLAUDE_CODE_PLAN Step 1)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Ktor server — port 8642 wala HTTP server (FINAL_PLAN Kadam 1).
    // Versions CLAUDE_CODE_PLAN Step 1 se (2.3.7).
    // NOTE: Plan me ktor-server-netty likha tha, par Netty Android par nahi
    // chalta (desktop JVM par tika hai) — isiliye Android ke liye bana CIO
    // engine wahi version (2.3.7) me rakha hai. Yahi woh badlav hai jis se
    // server asal phone par khada hoga.
    implementation("io.ktor:ktor-server-core:2.3.7")
    implementation("io.ktor:ktor-server-cio:2.3.7")
    implementation("io.ktor:ktor-server-content-negotiation:2.3.7")
    implementation("io.ktor:ktor-serialization-kotlinx-json:2.3.7")

    // Ktor client + OkHttp — provider calls ke liye (FINAL_PLAN Kadam 2).
    implementation("io.ktor:ktor-client-core:2.3.7")
    implementation("io.ktor:ktor-client-okhttp:2.3.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0") // sthir jaana-maana version

    // JSON (CLAUDE_CODE_PLAN Step 1)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")

    // Room — chhota SessionDB schema (FINAL_PLAN §3c, Kadam 1/4).
    // Version CLAUDE_CODE_PLAN Step 1 se (2.6.1).
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // WorkManager — cron tick (har 15 min, minimum periodic seema)
    // + Doze me bhi chalne wala kaam (FINAL_PLAN Kadam 8). AlarmManager
    // ka exact alarm iske saath chalta hai (CronScheduler).
    implementation("androidx.work:work-runtime-ktx:2.9.0")
}
