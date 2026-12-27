plugins {
    // The plugin's version is set in the root build.gradle.kts.
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing. The key never lives in this repository: CI writes it to a
// temporary file from GitHub's encrypted secrets and passes its location and
// passwords in these environment variables. With none of them set (a pull
// request from a fork, or a build on your own machine), the release APK is
// left unsigned and nothing claims to be signed with the grassyOS key.
val signingVars = listOf(
    "GRASSYOS_KEYSTORE",
    "GRASSYOS_KEYSTORE_PASSWORD",
    "GRASSYOS_KEY_ALIAS",
    "GRASSYOS_KEY_PASSWORD",
)
val signingEnv = signingVars.associateWith { System.getenv(it).orEmpty() }
val signWithKey = signingEnv.values.all { it.isNotEmpty() }
if (!signWithKey && signingEnv.values.any { it.isNotEmpty() }) {
    // Name the missing variables only, never a value.
    val missing = signingEnv.filterValues { it.isEmpty() }.keys
    throw GradleException("Release signing is half set up. Missing: ${missing.joinToString()}")
}

android {
    namespace = "grassyos.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "grassyos.app"
        minSdk = 27
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
    }

    signingConfigs {
        if (signWithKey) {
            create("release") {
                storeFile = file(signingEnv.getValue("GRASSYOS_KEYSTORE"))
                storePassword = signingEnv.getValue("GRASSYOS_KEYSTORE_PASSWORD")
                keyAlias = signingEnv.getValue("GRASSYOS_KEY_ALIAS")
                keyPassword = signingEnv.getValue("GRASSYOS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (signWithKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":kernel"))
    implementation(project(":ai"))
    // Runs the AI device's model on the phone. Same version as in ai/.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core:1.16.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
}
