// Modified from Phone Whisper by kafkasl for DictAI; see repository NOTICE.
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// A historical -PlocalFormatPrototype=true can no longer enable an executable formatter.
val localFormatPrototype = false
val syncClient = Properties().apply { file("sync-client.properties").inputStream().use { load(it) } }
val syncSupabaseUrl = providers.gradleProperty("dictaiSupabaseUrl").orElse(providers.environmentVariable("DICTAI_SUPABASE_URL")).orElse(syncClient.getProperty("url", ""))
val syncPublishableKey = providers.gradleProperty("dictaiSupabasePublishableKey").orElse(providers.environmentVariable("DICTAI_SUPABASE_PUBLISHABLE_KEY")).orElse(syncClient.getProperty("publishableKey", ""))
fun quotedConfig(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

android {
    namespace = "com.kafkasl.phonewhisper"
    compileSdk = 34

    buildFeatures {
        buildConfig = true
    }

    androidResources { noCompress += listOf("gguf", "litertlm") }
    // Keep the local ASR and isolated LFM3 LLM bundles; retired LiteRT runtime is never shipped.
    packaging.jniLibs.excludes += setOf("**/liblitertlm_jni.so")

    defaultConfig {
        applicationId = "com.uhama.whisperpin"
        minSdk = 30
        targetSdk = 34
        buildConfigField("boolean", "LOCAL_FORMAT_PROTOTYPE", localFormatPrototype.toString())
        buildConfigField("String", "SYNC_SUPABASE_URL", quotedConfig(syncSupabaseUrl.get()))
        buildConfigField("String", "SYNC_SUPABASE_PUBLISHABLE_KEY", quotedConfig(syncPublishableKey.get()))
        // The same applicationId was also published by the Gemma pilots up to code 41, then by
        // the 0.9.19-dictai build on code 48. Keep versionCode strictly above all of them, or
        // HyperOS silently refuses the install ("Application non installée" /
        // INSTALL_FAILED_VERSION_DOWNGRADE) instead of preserving the installed app's data.
        versionCode = 49
        versionName = "0.9.20-dictai"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters += "arm64-v8a" }

    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions { unitTests { isIncludeAndroidResources = true } }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.apache.commons:commons-compress:1.27.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("com.google.ai.edge.litertlm:litertlm-android:0.17.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("com.ibm.icu:icu4j:78.3")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
