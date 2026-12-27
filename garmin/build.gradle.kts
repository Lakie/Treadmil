import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :garmin — чистий Kotlin/JVM: неофіційне вивантаження тренувань у Garmin Connect (етап 5,
// рішення замовника; docs/dev/garmin.md). Обмін квитка SSO на токени (OAuth1 → OAuth2),
// оновлення токена, upload-service, черга з повторами. Без Android і без доступу до доріжки:
// вхід (WebView), Keystore і сповіщення — у :app.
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
    // TCX і SqlDb.
    implementation(project(":export"))
    // OkHttp 4.12: minSdk 21 (Р2), Apache 2.0; той самий, що в :updater.
    implementation(libs.okhttp)
    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.sqlite.jdbc)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
