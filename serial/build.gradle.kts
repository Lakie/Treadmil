import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :serial — мінімальний JNI до /dev/ttyS3 (ADR 0001, Р3): open(O_RDWR|O_NOCTTY) + termios
// raw 9600 8N1, читання з таймаутом і часовою міткою, запис кадрів, close() без записів у порт.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.lakie.treadmill.serial"
    compileSdk = 36
    // Версії NDK і CMake закріплені; CI ставить саме їх (див. ci.yml, крок «Install NDK and CMake»).
    ndkVersion = providers.gradleProperty("treadmill.ndkVersion").get()

    defaultConfig {
        minSdk = 23
        ndk {
            // Userspace R804 — 32-біт (ADR 0001, Р2).
            abiFilters += "armeabi-v7a"
        }
        externalNativeBuild {
            cmake {
                cFlags += listOf("-Wall", "-Wextra", "-Werror")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = providers.gradleProperty("treadmill.cmakeVersion").get()
        }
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
    api(project(":link"))
}
