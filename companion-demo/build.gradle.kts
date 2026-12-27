import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :companion-demo — окремий debug-APK для спайку С4 (docs/hardware/companion/spike-c4.md):
// приймач :companion на весь екран або в «центральному вікні» 1520×868, поле IP, діагностика.
// У :app не інтегрований (оболонку робить етап 3). Не публікується в релізах.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.lakie.treadmill.companion.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.lakie.treadmill.companion.demo"
        minSdk = 23
        //noinspection ExpiredTargetSdkVersion
        targetSdk = 23
        versionCode = 1
        versionName = "0.1-spike"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
        abortOnError = true
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":companion"))
}
