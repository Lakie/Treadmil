import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :api — публічний контракт TreadmillService (ADR 0001, Р5): AIDL ITreadmill, ITreadmillListener,
// TreadmillState і константи. Без залежностей від інших модулів, щоб сторонні розробники могли
// взяти лише його.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.lakie.treadmill.api"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
