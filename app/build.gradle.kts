import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Version: base MAJOR.MINOR from version.properties; CI passes the computed values
// (scripts/version.sh) as -Pwalkie.versionName / -Pwalkie.versionCode.
val versionProps = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
val baseVersion = "${versionProps.getProperty("major")}.${versionProps.getProperty("minor")}"
val appVersionName = providers.gradleProperty("walkie.versionName").orNull ?: "$baseVersion.0-local"
val appVersionCode = providers.gradleProperty("walkie.versionCode").orNull?.toInt() ?: 1
// GitHub "owner/repo" the in-app updater reads releases from; blank disables it.
val updateRepo = providers.gradleProperty("walkie.updateRepo").orNull ?: "jeydweirdough/walkie-talkie"

// Stable app signing key, provided by CI (or you) via env vars. Never commit keystores.
// Every published APK MUST be signed with the same key, or Android refuses in-app updates.
val stableKeystore: String? = System.getenv("WALKIE_KEYSTORE_PATH")

android {
    namespace = "app.walkie"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.walkie"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    signingConfigs {
        if (stableKeystore != null) {
            create("stable") {
                storeFile = file(stableKeystore)
                storePassword = System.getenv("WALKIE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("WALKIE_KEY_ALIAS")
                keyPassword = System.getenv("WALKIE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // CI-published builds use the stable key; local builds keep the per-machine debug key.
            signingConfigs.findByName("stable")?.let { signingConfig = it }
        }
        release {
            signingConfig = signingConfigs.findByName("stable")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.play.services.nearby)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.core) // offline QR generate + decode
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json) // real org.json for JVM tests (Android's is a stub there)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.junit)
}
