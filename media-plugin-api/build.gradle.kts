// :media-plugin-api — публічний контракт файлових плагінів програвання (docs/dev/media-plugins.md).
// Apache 2.0, без залежностей і без внутрішньої логіки консолі: Java-інтерфейси, які реалізує плагін
// (PlaybackEngine, PlaybackSession, PlaybackListener), константи формату й AIDL між консоллю та її
// ізольованим процесом плагінів. Сторонній (зокрема GPL) плагін компілюється проти цього модуля.
plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.lakie.treadmill.media.plugin"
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
