import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :companion-core — чистий Kotlin/JVM (ADR 0001, Р14.3, етап 7): логіка приймача стріму компаньйона —
// MPEG-TS, H.264, Opus/AAC, протокол керування, дотики, синхронізація, стан з'єднання. Без Android.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
