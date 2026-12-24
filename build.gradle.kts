plugins {
    kotlin("jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
// The Android Gradle plugin is declared in app/build.gradle.kts, so machines
// without Google's Maven repository can still build the kernel.
