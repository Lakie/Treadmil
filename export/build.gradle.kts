import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :export — чистий Kotlin/JVM (ADR 0001, Р5, Р8, Р9, етап 5): історія тренувань назовні —
// модель сесії, TCX і CSV, схема БД історії з міграціями, перевірка запитів ContentProvider,
// інтерфейси приймачів (HistorySink, HealthSink). Без Android і без мережі; працює на API 23
// (без java.time). Android-обгортки (FileSink, HistoryProvider) — у :app.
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
    // Лише тести: справжній SQLite для міграції схеми й запитів провайдера (Apache 2.0).
    testImplementation(libs.sqlite.jdbc)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
