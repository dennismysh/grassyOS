import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

// Bytecode for Java 17, which Android and any recent JDK run.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // Chasm's host-function API uses Kotlin context parameters.
        freeCompilerArgs.add("-Xcontext-parameters")
    }
}

dependencies {
    implementation("io.github.charlietap.chasm:chasm:2.5.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // The tests read the shared test disks in spec/testdisks.
    systemProperty("grassyos.root", rootProject.projectDir.absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
