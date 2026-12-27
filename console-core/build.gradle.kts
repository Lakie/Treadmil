import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :console-core — чистий Kotlin/JVM: логіка UI консолі без Android (етап 3) — машина екранів,
// форматування, зони пульсу, запис тренування й підсумок, профілі, плитки лаунчера, тонка панель,
// контролер дій людини (інваріант «UI не шле STOP сам»). Android-обгортка — у :app.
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
    // SqlDb для сховища бібліотеки тренувань (WorkoutLibraryStore): та сама БД, що й історія.
    api(project(":export"))
    // Лише тести: рушій програм проти реального ядра керування й віртуальної доріжки.
    testImplementation(project(":control"))
    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    // Лише тести: справжній SQLite для таблиць бібліотеки тренувань.
    testImplementation(libs.sqlite.jdbc)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // UiStopCallSitesTest і QaConsoleTest читають джерела :app — це входи задачі, інакше
    // результат береться з кешу після зміни лише в app/ (BUG-18).
    inputs.dir(rootProject.file("app/src/main/kotlin")).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("appSources")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
