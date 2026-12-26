# Збірка і встановлення

Стек і модулі — `docs/adr/0001-console-app-architecture.md` (Р2, Р3). Зараз у репозиторії:

| Модуль | Що | Потрібен Android SDK |
|---|---|---|
| `:protocol` | кодек кадрів лінку клавіатура ⇄ консоль, модель стану, ліміти; золоті тести на `docs/protocol/dumps/` | ні |
| `:app` | мінімальний застосунок: домашній екран з назвою, версією і номером збірки | так |

## Що потрібно (macOS)

- **JDK 17** (наприклад, `brew install --cask temurin@17`). Новіші JDK теж працюють, але CI збирає на 17.
- **Android SDK** — найпростіше через Android Studio (SDK Manager: *Android SDK Platform 36*, *Build-Tools*, *Platform-Tools*).
  Без Studio: `brew install --cask android-commandlinetools`, потім `sdkmanager "platforms;android-36" "build-tools;35.0.0" "platform-tools"`.
- Шлях до SDK — змінна `ANDROID_HOME` (у `~/.zshrc`: `export ANDROID_HOME="$HOME/Library/Android/sdk"`) або файл `local.properties` у корені з рядком `sdk.dir=/Users/<ви>/Library/Android/sdk` (файл у `.gitignore`).
- Gradle ставити не треба: `./gradlew` сам завантажить закріплену версію (перевіряється SHA-256).

## Команди

```sh
./gradlew :protocol:test                  # тести протоколу (без Android SDK)
./gradlew :app:assembleDebug              # debug-APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug                  # lint
./gradlew :app:assembleRelease            # release-APK; без ключа — app-release-unsigned.apk
```

Машина без Android SDK (або без доступу до maven.google.com) — лише JVM-модулі:

```sh
./gradlew -Ptreadmill.jvmOnly=true :protocol:test
```

Debug-збірка має інший `applicationId` (суфікс `.debug`), тож ставиться поруч із релізною і не конфліктує з її підписом.

## Параметри збірки (для форків)

Задаються без правок коду: змінною середовища `TREADMILL_<КЛЮЧ>` (має пріоритет), `-Ptreadmill.<ключ>=…` або в `~/.gradle/gradle.properties`. Значення за замовчуванням — у `gradle.properties`.

| Властивість | Змінна | Що |
|---|---|---|
| `treadmill.applicationId` | `TREADMILL_APPLICATION_ID` | applicationId (namespace коду не змінюється) |
| `treadmill.versionName` | `TREADMILL_VERSION_NAME` | базова версія; CI бере версію з тегу `vX.Y.Z` або додає суфікс dev-збірки |
| `treadmill.versionCode` | `TREADMILL_VERSION_CODE` | CI ставить `1000 + номер запуску` workflow релізу (монотонно) |
| `treadmill.otaRepo` | `TREADMILL_OTA_REPO` | `owner/repo`, з релізів якого планшет братиме OTA; CI підставляє поточний репозиторій |
| `treadmill.otaManifestPubkey` | `TREADMILL_OTA_MANIFEST_PUBKEY` | публічний ключ маніфесту OTA (base64 DER); CI виводить його з секрету `OTA_MANIFEST_PRIVATE_KEY` |

Ключ підпису релізу — лише змінними середовища `TREADMILL_KEYSTORE_FILE`, `TREADMILL_KEYSTORE_PASSWORD`, `TREADMILL_KEY_ALIAS`, `TREADMILL_KEY_PASSWORD` (див. `docs/dev/signing.md`). У файли проєкту їх не записувати.

## Встановлення на планшет R804 через adb

Планшет: Налаштування › Про планшет › 7 разів «Номер збірки» → Параметри розробника › «Налагодження USB». Або adb по Wi-Fi, якщо його вже ввімкнено.

```sh
adb devices                                         # планшет має бути у списку як device
adb install -r app/build/outputs/apk/debug/app-debug.apk
# або готова збірка з GitHub Releases:
curl -LO https://github.com/Lakie/Treadmil/releases/download/dev-<гілка>/treadmill-app.apk
adb install -r treadmill-app.apk
adb shell am start -n io.github.lakie.treadmill/.app.MainActivity            # релізна
adb shell am start -n io.github.lakie.treadmill.debug/.app.MainActivity      # debug
```

`<гілка>` у тегі — ім'я гілки, де всі символи, крім `A-Z a-z 0-9 . _ -`, замінено на `-` (`claude/foo` → `dev-claude-foo`).

- `INSTALL_FAILED_UPDATE_INCOMPATIBLE` — на планшеті та сама програма з іншим підписом (наприклад, debug замість релізу або збірка форку). Видалити: `adb uninstall <applicationId>` (дані програми зникнуть).
- Застосунок заявляє себе домашнім екраном (HOME). Після встановлення Android спитає, який лаунчер використовувати; призначити за замовчуванням можна там же або пізніше скриптом провізіонування (ADR, Р7.8).
- Доріжка від застосунку не залежить: зараз він нічого не пише в порт `/dev/ttyS3`, тож розробляти можна без підключеного до доріжки планшета.

## CI і релізи

- `.github/workflows/ci.yml` — на кожен pull request: тести `:protocol`, `:app:assembleDebug`, lint; debug-APK — артефакт запуску.
- `.github/workflows/release.yml` — на push: той самий CI, потім підпис і реліз:
  - push у гілку → ковзний pre-release `dev-<гілка>` (тег перезаписується на кожен push);
  - тег `vX.Y.Z` → stable-реліз;
  - активи: `treadmill-app.apk`, `manifest.json`, `manifest.json.sig`.
  - Без секретів підпису (свіжий форк) реліз пропускається з повідомленням, workflow зелений.
- Власний раннер — `docs/dev/self-hosted-runner.md`.
