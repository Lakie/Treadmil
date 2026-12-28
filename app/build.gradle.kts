import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Параметр збірки: спершу змінна середовища `TREADMILL_X` (так його задає CI), потім
 * Gradle-властивість `treadmill.x` (`-P…`, gradle.properties), потім [default].
 * Так форк перевизначає applicationId, OTA-репозиторій і ключ без правок коду (ADR 0001, Р12.1).
 */
fun buildParam(name: String, default: String = ""): String {
    val env = "TREADMILL_" + name.replace(Regex("([a-z])([A-Z])"), "$1_$2").uppercase()
    return providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }
        ?: providers.gradleProperty("treadmill.$name").orNull?.takeIf { it.isNotBlank() }
        ?: default
}

/** Рядок для BuildConfig (Java-літерал). */
fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val appId = buildParam("applicationId", "io.github.lakie.treadmill")
val appVersionName = buildParam("versionName", "0.0.0-local")
val appVersionCode = buildParam("versionCode", "1").toInt()
val otaRepo = buildParam("otaRepo")
// Порожній ключ маніфесту = OTA вимкнено: :updater не прийме жодного маніфесту (ADR 0001, Р7.3).
val otaManifestPubkey = buildParam("otaManifestPubkey")
val otaChannel = buildParam("otaChannel", "local")
// Пакет OTA-агента (:updater), якому консоль повідомляє «стартувала» / «здорова» (Р7.7).
val updaterId = buildParam("updaterApplicationId", "$appId.updater")
val gitSha = buildParam("gitSha", "unknown")
val buildNumber = buildParam("buildNumber", "local")

require(Regex("""[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+""").matches(otaRepo)) { "treadmill.otaRepo='$otaRepo': очікується owner/repo" }
require(appVersionCode in 1..2_100_000_000) { "versionCode $appVersionCode поза межами Android" }

// Ключ підпису релізу — лише зі змінних середовища (CI розгортає його з секретів у тимчасову теку).
val keystorePath: String? = providers.environmentVariable("TREADMILL_KEYSTORE_FILE").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "io.github.lakie.treadmill"
    compileSdk = 36

    defaultConfig {
        applicationId = appId
        minSdk = 23
        // targetSdk 23 свідомо (ADR 0001, Р2): пристрій один, Play не потрібен.
        //noinspection ExpiredTargetSdkVersion
        targetSdk = 23
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField("String", "OTA_REPO", quoted(otaRepo))
        buildConfigField("String", "OTA_MANIFEST_PUBKEY", quoted(otaManifestPubkey))
        buildConfigField("String", "OTA_CHANNEL", quoted(otaChannel))
        buildConfigField("String", "GIT_SHA", quoted(gitSha))
        buildConfigField("String", "BUILD_NUMBER", quoted(buildNumber))
        buildConfigField("String", "UPDATER_PACKAGE", quoted(updaterId))
        manifestPlaceholders["updaterPackage"] = updaterId
        ndk {
            // :serial (JNI до /dev/ttyS3) — лише 32-біт, як userspace R804 (ADR 0001, Р2).
            abiFilters += "armeabi-v7a"
        }
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("TREADMILL_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("TREADMILL_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("TREADMILL_KEY_PASSWORD").orNull
                // API 23 не знає схеми v3+; v1 потрібна для Android < 7.
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Без ключа — непідписаний app-release-unsigned.apk (форки, PR, локально).
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            buildConfigField("String", "UPDATER_PACKAGE", quoted("$updaterId.debug"))
            manifestPlaceholders["updaterPackage"] = "$updaterId.debug"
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
        // targetSdk 23 — рішення ADR, не помилка.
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
    implementation(project(":protocol"))
    implementation(project(":api"))
    implementation(project(":control"))
    implementation(project(":serial"))
    // Також несе діагностику П8 (TlsCheck), яку tools/checks/p8-tls.sh запускає через app_process.
    implementation(project(":updater-core"))
    implementation(project(":console-core"))
    // Експорт (TCX, CSV), схема історії з міграціями, запити ContentProvider (етап 5).
    implementation(project(":export"))
    // Неофіційне вивантаження в Garmin Connect (етап 5, docs/dev/garmin.md); OkHttp — той самий, що в :updater.
    implementation(project(":garmin"))
    implementation(project(":diag"))
    // Музика й відео з флешки: фільтр, черга, томи (docs/dev/usb-media.md).
    implementation(project(":usb-media"))
    // BLE-пульсометр: розбір 0x2A37, вибір джерела, автомат з'єднання (docs/dev/heart-rate.md).
    implementation(project(":hr"))
    // Файлові плагіни програвання: контракт (Apache) і логіка; код плагіна — лише в ізольованому
    // процесі :plugin (docs/dev/media-plugins.md).
    implementation(project(":media-plugin-api"))
    implementation(project(":media-plugins"))
    implementation(libs.okhttp)
    // Приймач компаньйона (етап 7) — окремий процес :companion; консоль керує ним через CompanionClient.
    implementation(project(":companion"))
}
