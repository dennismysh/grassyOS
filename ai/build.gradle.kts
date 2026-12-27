import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":kernel"))
    // LiteRT-LM has the same classes in an Android and a desktop package. The
    // app brings the Android one, so this module only compiles against them.
    compileOnly("com.google.ai.edge.litertlm:litertlm-jvm:0.21.0")
    testImplementation("com.google.ai.edge.litertlm:litertlm-jvm:0.21.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Set to LARGE or SMALL to fetch that model and ask it questions.
    val model = providers.environmentVariable("GRASSYOS_AI_MODEL").orNull
    inputs.property("model", model ?: "")
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = model != null
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
