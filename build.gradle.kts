plugins {
    kotlin("jvm") version "2.2.10"
    application
}

group = "local.mangadl"
version = "1.0.0"

repositories {
    mavenCentral()
    google()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.clquwu:kotatsu-parsers-redo:22e1c623c9") {
        exclude(group = "org.json", module = "json")
    }
    implementation("org.json:json:20240303")
    implementation("com.squareup.okhttp3:okhttp:5.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.sejda.imageio:webp-imageio:0.1.6")
}

application {
    mainClass.set("local.mangadl.MainKt")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-opt-in=org.koitharu.kotatsu.parsers.InternalParsersApi")
    }
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}
