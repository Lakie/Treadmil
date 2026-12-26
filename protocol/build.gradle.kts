import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :protocol — чистий Kotlin/JVM, без Android (ADR 0001, Р3): кодек кадрів лінку
// «клавіатура ⇄ консоль», модель стану, ліміти. Тестується на ПК на всіх дампах.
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
    // Золоті тести читають дампи прямо з docs/protocol/dumps — без копій.
    val dumps = rootProject.layout.projectDirectory.dir("docs/protocol/dumps")
    inputs.dir(dumps).withPropertyName("protocolDumps").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("treadmill.dumpsDir", dumps.asFile.absolutePath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
