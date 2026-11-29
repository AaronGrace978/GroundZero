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
        // Optional map-server overrides for commercial builds (empty = public OpenStreetMap services).
        buildConfigField("String", "NOMINATIM_URL", "\"${prop("GZ_NOMINATIM_URL") ?: ""}\"")
        buildConfigField("String", "OSRM_URL", "\"${prop("GZ_OSRM_URL") ?: ""}\"")
        buildConfigField("String", "OVERPASS_URLS", "\"${prop("GZ_OVERPASS_URLS") ?: ""}\"")
    }

    val releaseKeystore = prop("GZ_KEYSTORE_PATH")?.takeIf { it.isNotBlank() && file(it).exists() }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = prop("GZ_KEYSTORE_PASSWORD")
                keyAlias = prop("GZ_KEY_ALIAS")
                keyPassword = prop("GZ_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // No release keystore: use the debug config (AGP creates its keystore on demand).
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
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
    implementation("androidx.security:security-crypto:1.1.0")
}
