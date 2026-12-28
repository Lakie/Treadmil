import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :hr — Bluetooth-пульсометр (docs/dev/heart-rate.md): розбір BLE Heart Rate (0x2A37) і батареї,
// вибір джерела пульсу (BLE / поручні), свіжість, backoff, послідовна черга GATT, автомат з'єднання.
// Чистий JVM: жодних команд доріжці (тест-сторож).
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
    // Лише для тесту: поріг свіжості пульсу збігається з рушієм програм.
    testImplementation(project(":console-core"))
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
