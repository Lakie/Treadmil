import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :diag — діагностичний журнал консолі (кільцевий, з ротацією) і доступ до нього без кабелю:
// zip, HTTP лише для читання в локальній мережі з PIN (docs/dev/debug-logs.md). Чистий JVM:
// жодного доступу до команд доріжки — лише запис рядків і читання файлів журналу.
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
    // Transport (декоратор TX/RX) і розбір кадрів.
    implementation(project(":link"))
    implementation(project(":protocol"))
    // ClockSanity: позначка `[час?]` до синхронізації годинника (docs/dev/clock.md).
    implementation(project(":export"))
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
