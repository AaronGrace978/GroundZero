import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun prop(name: String): String? =
    (project.findProperty(name) as String?) ?: localProps.getProperty(name) ?: System.getenv(name)

val arcoreApiKey = prop("ARCORE_API_KEY") ?: ""
val appVersionName = prop("GZ_VERSION_NAME") ?: "0.1.0"
val appVersionCode = (prop("GZ_VERSION_CODE") ?: "1").toInt()

android {
    namespace = "com.groundzero.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.groundzero.app"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        manifestPlaceholders["arcoreApiKey"] = arcoreApiKey
        buildConfigField("boolean", "GEOSPATIAL_ENABLED", (arcoreApiKey.isNotBlank()).toString())
    }

    signingConfigs {
        create("release") {
            val ks = prop("GZ_KEYSTORE_PATH")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = prop("GZ_KEYSTORE_PASSWORD")
                keyAlias = prop("GZ_KEY_ALIAS")
                keyPassword = prop("GZ_KEY_PASSWORD")
            } else {
                // No release keystore configured: fall back to the debug key so the APK still installs.
                val debug = getByName("debug")
                storeFile = debug.storeFile
                storePassword = debug.storePassword
                keyAlias = debug.keyAlias
                keyPassword = debug.keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.ar:core:1.57.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
