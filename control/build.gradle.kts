import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :control — чистий Kotlin/JVM (ADR 0001, Р4, Р5): ядро TreadmillService без Android —
// клієнти й токени, дозволи «керування» і «запуск» на пару пакет + сертифікат, згода на консолі,
// стан для ITreadmill, транспорт-емулятор. Android-обгортка (Binder, порт, сповіщення) — у :app.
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
    api(project(":link"))
    api(project(":emulator"))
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
