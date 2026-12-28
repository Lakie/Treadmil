rootProject.name = "Treadmil"

// `-Ptreadmill.jvmOnly=true` — збірка без Android-модулів (машина без Android SDK
// або без доступу до maven.google.com): лише `:protocol` і його тести.
val jvmOnly = providers.gradleProperty("treadmill.jvmOnly").orNull == "true"

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (!jvmOnly) {
            google {
                content {
                    includeGroupByRegex("""com\.android(\..*)?""")
                    includeGroupByRegex("""androidx(\..*)?""")
                    includeGroupByRegex("""com\.google(\..*)?""")
                }
            }
        }
        mavenCentral()
    }
}

// Чисті JVM-модулі збираються без Android SDK.
include(":protocol", ":link", ":emulator", ":updater-core", ":control", ":companion-core", ":console-core", ":export", ":garmin", ":diag", ":usb-media", ":media-plugins", ":hr")

if (!jvmOnly) {
    include(":app", ":serial", ":updater", ":api", ":companion", ":companion-demo", ":media-plugin-api", ":media-plugin-sample")
    // Приймач компаньйона; тека companion/ зайнята образом Raspberry Pi.
    project(":companion").projectDir = file("companion-android")
}
