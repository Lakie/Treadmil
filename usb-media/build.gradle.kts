import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :usb-media — логіка програвання медіа з USB-флешки (docs/dev/usb-media.md): фільтр, сортування,
// черга й перемішування, пошук томів, реакція на зникнення носія. Чистий JVM без залежностей
// від лінку: плеєр не має жодного доступу до доріжки (тест-сторож).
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
