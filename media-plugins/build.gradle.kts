import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :media-plugins — логіка файлових плагінів програвання (docs/dev/media-plugins.md): маніфест,
// перевірка архіву .tplug (підпис ECDSA, хеші, шляхи), TOFU-відбитки, вибір рушія, сторож збоїв.
// Чистий JVM; сам код плагіна тут не завантажується (лише в ізольованому процесі :plugin).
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
    implementation(project(":usb-media"))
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
