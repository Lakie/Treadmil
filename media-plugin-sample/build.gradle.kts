// :media-plugin-sample — приклад файлового плагіна програвання (Apache 2.0) на Android MediaPlayer
// для наскрізної перевірки контракту (docs/dev/media-plugins.md). APK не встановлюється: задача
// packPlugin бере з нього classes.dex і збирає підписаний build/outputs/plugin/sample-player.tplug
// тим самим PackTool, яким може користуватися сторонній репозиторій.
plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.lakie.treadmill.plugin.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.lakie.treadmill.plugin.sample"
        minSdk = 23
        //noinspection ExpiredTargetSdkVersion
        targetSdk = 23
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi", "MissingApplicationIcon")
        abortOnError = true
        checkReleaseBuilds = false
    }
}

// Контракт потрапляє і в dex плагіна, але в ізольованому процесі класи контракту беруться з
// консолі (батьківський ClassLoader має пріоритет).
dependencies {
    implementation(project(":media-plugin-api"))
}

val packTool: Configuration by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    packTool(project(":media-plugins"))
}

val dexDir = layout.buildDirectory.dir("plugin/dex")

val extractDex by tasks.registering(Copy::class) {
    dependsOn("assembleDebug")
    from(zipTree(layout.buildDirectory.file("outputs/apk/debug/media-plugin-sample-debug.apk"))) { include("classes.dex") }
    into(dexDir)
}

tasks.register<JavaExec>("packPlugin") {
    group = "build"
    description = "Збирає підписаний sample-player.tplug (тестовий ключ — новий на кожне збирання)."
    dependsOn(extractDex)
    classpath = packTool
    mainClass.set("io.github.lakie.treadmill.mediaplugins.PackTool")
    val out = layout.buildDirectory.file("outputs/plugin/sample-player.tplug")
    outputs.file(out)
    doFirst {
        args(
            out.get().asFile.path, "-",
            "id=io.github.lakie.treadmill.plugin.sample",
            "name=Sample player (MediaPlayer)",
            "version=1.0", "versionCode=1", "contract=1",
            "entry=io.github.lakie.treadmill.plugin.sample.SampleEngine",
            "dex=classes.dex", "abi=",
            "videoExtensions=3gp,ts", "audioExtensions=amr,mid,midi",
            "license=Apache-2.0", "source=https://github.com/Lakie/Treadmil",
            "--",
            "classes.dex=" + dexDir.get().file("classes.dex").asFile.path,
            "LICENSE=" + rootProject.file("LICENSE").path,
        )
    }
}
