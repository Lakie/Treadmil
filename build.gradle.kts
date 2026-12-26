// Плагіни підключаються через buildscript, а не через `plugins { ... apply false }`,
// щоб у режимі `treadmill.jvmOnly=true` Android Gradle Plugin навіть не завантажувався
// (AGP є лише в репозиторії Google). Обидва плагіни мають бути в одному classloader —
// KGP шукає класи AGP.
buildscript {
    val jvmOnly = providers.gradleProperty("treadmill.jvmOnly").orNull == "true"
    repositories {
        if (!jvmOnly) google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
        if (!jvmOnly) classpath(libs.android.gradle.plugin)
    }
}
