pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.android.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://repo1.maven.org/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            content {
                // LiteRT-LM, which runs the AI device's model.
                includeGroupByRegex("com\\.google\\.ai\\.edge.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.android.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://repo1.maven.org/maven2/")
        mavenCentral()
    }
}

rootProject.name = "grassyOS"

// The kernel is plain Kotlin and builds anywhere with a JDK.
include(":kernel")

// The AI device's model runner. It also runs on a computer, where its tests do.
include(":ai")

// The Android app needs the Android SDK. Leave it out where there is none, so
// the kernel and its tests still build on a machine without the SDK.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
if (hasAndroidSdk) {
    include(":app")
} else {
    logger.lifecycle("No Android SDK found: building the kernel only.")
}
