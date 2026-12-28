import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :updater — окремий маленький APK, OTA-агент (ADR 0001, Р7): перевіряє канал GitHub Releases,
// ставить :app і себе через `su 0 pm install -r`, стежить за здоров'ям нової версії і відкочує.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/** Як у :app: змінна середовища `TREADMILL_X` > Gradle-властивість `treadmill.x` > [default]. */
fun buildParam(name: String, default: String = ""): String {
    val env = "TREADMILL_" + name.replace(Regex("([a-z])([A-Z])"), "$1_$2").uppercase()
    return providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }
        ?: providers.gradleProperty("treadmill.$name").orNull?.takeIf { it.isNotBlank() }
        ?: default
}

fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val appId = buildParam("applicationId", "io.github.lakie.treadmill")
// Пакет агента — окремий, щоб переживати переустановку :app.
val updaterId = buildParam("updaterApplicationId", "$appId.updater")
val appVersionName = buildParam("versionName", "0.0.0-local")
val appVersionCode = buildParam("versionCode", "1").toInt()
val otaRepo = buildParam("otaRepo")
val otaManifestPubkey = buildParam("otaManifestPubkey")
val otaChannel = buildParam("otaChannel", "local")
// Гілка для каналу dev (тег dev-<слаг>); CI задає TREADMILL_OTA_BRANCH = ім'я гілки.
val otaBranch = buildParam("otaBranch")
val gitSha = buildParam("gitSha", "unknown")
val buildNumber = buildParam("buildNumber", "local")
val keystorePath: String? = providers.environmentVariable("TREADMILL_KEYSTORE_FILE").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "io.github.lakie.treadmill.updater.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = updaterId
        minSdk = 23
        //noinspection ExpiredTargetSdkVersion
        targetSdk = 23
        versionCode = appVersionCode
        versionName = appVersionName
        ndk {
            abiFilters += "armeabi-v7a"
        }

        buildConfigField("String", "OTA_REPO", quoted(otaRepo))
        buildConfigField("String", "OTA_MANIFEST_PUBKEY", quoted(otaManifestPubkey))
        buildConfigField("String", "OTA_CHANNEL", quoted(otaChannel))
        buildConfigField("String", "OTA_BRANCH", quoted(otaBranch))
        buildConfigField("String", "GIT_SHA", quoted(gitSha))
        buildConfigField("String", "BUILD_NUMBER", quoted(buildNumber))
        buildConfigField("String", "APP_PACKAGE", quoted(appId))
        manifestPlaceholders["appPackage"] = appId
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("TREADMILL_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("TREADMILL_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("TREADMILL_KEY_PASSWORD").orNull
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // debug-агент оновлює debug-збірку :app.
            buildConfigField("String", "APP_PACKAGE", quoted("$appId.debug"))
            manifestPlaceholders["appPackage"] = "$appId.debug"
        }
    }

    buildFeatures {
        buildConfig = true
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
    implementation(project(":updater-core"))
    // Лише ClockSanity (годинник без RTC, docs/dev/clock.md): чистий Kotlin без залежностей.
    implementation(project(":export"))
    implementation(project(":api"))
    implementation(project(":link"))
    implementation(project(":serial"))
    implementation(libs.okhttp)
}
