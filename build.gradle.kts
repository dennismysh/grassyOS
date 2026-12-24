// The Android Gradle plugin goes on the root classpath, next to the Kotlin
// plugin, because the two must share a class loader. It is added only when an
// Android SDK is present, so machines without Google's Maven repository can
// still build and test the kernel.
buildscript {
    val sdk = System.getenv("ANDROID_HOME") != null ||
        System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        if (sdk) classpath("com.android.tools.build:gradle:9.5.3")
    }
}

plugins {
    kotlin("jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
