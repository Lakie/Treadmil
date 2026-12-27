import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :companion — приймач стріму компаньйона на R804 (ADR 0001, Р14.3, етап 7): MPEG-TS/TCP →
// MediaCodec (H.264 → Surface, Opus/AAC → AudioTrack), дотики → канал керування. Уся логіка, що
// не потребує Android, — у :companion-core (тести на JVM). Тека companion-android/, бо companion/ —
// образ і сервіси Raspberry Pi.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.lakie.treadmill.companion"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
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
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":companion-core"))
}
