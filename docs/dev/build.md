# Збірка і встановлення

Стек і модулі — `docs/adr/0001-console-app-architecture.md` (Р2, Р3). Зараз у репозиторії:

| Модуль | Що | Потрібен Android SDK |
|---|---|---|
| `:protocol` | кодек кадрів лінку клавіатура ⇄ консоль, модель стану, ліміти; золоті тести на `docs/protocol/dumps/` | ні |
| `:link` | лінк з клавіатурою: стан зв'язку й руху, TX кожні 200 мс, арбітр джерел, послідовність старту; інваріант «жодного автоматичного STOP» | ні |
| `:emulator` | віртуальна доріжка для тестів і режиму «без доріжки» | ні |
| `:serial` | JNI до `/dev/ttyS3`: raw 9600 8N1, читання з таймаутом і часом, `close()` без записів; NDK і CMake закріплені в `gradle.properties` | так (+NDK) |
| `:updater-core` | OTA без Android: маніфест, підпис ECDSA, sha256, рішення «ставити / ні», здоров'я й відкат, вбудовані корені CA, діагностика TLS (П8) | ні |
| `:updater` | OTA-агент — окремий APK `<applicationId>.updater` (ADR 0001, Р7) | так (+NDK) |
| `:control` | ядро сервісу без Android: токени, дозволи «керування» / «запуск» на пару пакет + сертифікат, згода, хост лінку (watchdog, перемикання доріжка / емулятор), емулятор як транспорт | ні |
| `:api` | публічний контракт сервісу: AIDL `ITreadmill`, `ITreadmillListener`, `TreadmillState`, константи `TreadmillApi` | так |
| `:app` | `TreadmillService` (процес `:link`, єдиний власник `/dev/ttyS3`) і мінімальний екран перевірки: стан, кнопки, «СТОП», перемикач «доріжка / емулятор»; повідомляє агенту «стартувала» / «здорова» | так (+NDK) |

## Що потрібно (macOS)

- **JDK 17** (наприклад, `brew install --cask temurin@17`). Новіші JDK теж працюють, але CI збирає на 17.
- **Android SDK** — найпростіше через Android Studio (SDK Manager: *Android SDK Platform 36*, *Build-Tools*, *Platform-Tools*).
  Без Studio: `brew install --cask android-commandlinetools`, потім `sdkmanager "platforms;android-36" "build-tools;35.0.0" "platform-tools"`.
- Шлях до SDK — змінна `ANDROID_HOME` (у `~/.zshrc`: `export ANDROID_HOME="$HOME/Library/Android/sdk"`) або файл `local.properties` у корені з рядком `sdk.dir=/Users/<ви>/Library/Android/sdk` (файл у `.gitignore`).
- Gradle ставити не треба: `./gradlew` сам завантажить закріплену версію (перевіряється SHA-256).

## Команди

```sh
./gradlew :protocol:test :link:test :emulator:test :updater-core:test :control:test   # JVM-тести (без Android SDK)
./gradlew :app:assembleDebug              # debug-APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug                  # lint
./gradlew :app:assembleRelease            # release-APK; без ключа — app-release-unsigned.apk
```

Машина без Android SDK (або без доступу до maven.google.com) — лише JVM-модулі:

```sh
./gradlew -Ptreadmill.jvmOnly=true :protocol:test :link:test :emulator:test :updater-core:test :control:test
```

Debug-збірка має інший `applicationId` (суфікс `.debug`), тож ставиться поруч із релізною і не конфліктує з її підписом.

## Параметри збірки (для форків)

Задаються без правок коду: змінною середовища `TREADMILL_<КЛЮЧ>` (має пріоритет), `-Ptreadmill.<ключ>=…` або в `~/.gradle/gradle.properties`. Значення за замовчуванням — у `gradle.properties`.

| Властивість | Змінна | Що |
|---|---|---|
| `treadmill.applicationId` | `TREADMILL_APPLICATION_ID` | applicationId (namespace коду не змінюється) |
| `treadmill.versionName` | `TREADMILL_VERSION_NAME` | базова версія; CI бере версію з тегу `vX.Y.Z` або додає суфікс dev-збірки |
| `treadmill.versionCode` | `TREADMILL_VERSION_CODE` | versionCode локальної збірки. CI ставить `treadmill.versionCodeBase` + номер запуску workflow релізу і відмовляється публікувати код, не більший за поточний у маніфесті каналу |
| `treadmill.versionCodeBase` | — | база versionCode у CI (лише збільшувати, наприклад після перейменування workflow) |
| `treadmill.otaRepo` | `TREADMILL_OTA_REPO` | `owner/repo`, з релізів якого планшет братиме OTA; CI підставляє поточний репозиторій |
| `treadmill.otaManifestPubkey` | `TREADMILL_OTA_MANIFEST_PUBKEY` | публічний ключ маніфесту OTA (base64 DER); CI виводить його з секрету `OTA_MANIFEST_PRIVATE_KEY`. **Порожній — OTA вимкнено**: збірка не прийматиме жодного маніфесту |

Ключ підпису релізу — лише змінними середовища `TREADMILL_KEYSTORE_FILE`, `TREADMILL_KEYSTORE_PASSWORD`, `TREADMILL_KEY_ALIAS`, `TREADMILL_KEY_PASSWORD` (див. `docs/dev/signing.md`). У файли проєкту їх не записувати.

## Встановлення на планшет R804 через adb

Планшет: Налаштування › Про планшет › 7 разів «Номер збірки» → Параметри розробника › «Налагодження USB». Або adb по Wi-Fi, якщо його вже ввімкнено.

```sh
adb devices                                         # планшет має бути у списку як device
adb install -r app/build/outputs/apk/debug/app-debug.apk
# або готова збірка з GitHub Releases:
curl -LO https://github.com/Lakie/Treadmil/releases/download/dev-<гілка>/treadmill-app.apk
curl -LO https://github.com/Lakie/Treadmil/releases/download/dev-<гілка>/treadmill-updater.apk
adb install -r treadmill-updater.apk     # агент — першим (дозвіл OTA_SIGNAL)
adb install -r treadmill-app.apk
adb shell am start -n io.github.lakie.treadmill/.app.MainActivity            # релізна
adb shell am start -n io.github.lakie.treadmill.debug/.app.MainActivity      # debug
```

Тег dev-каналу будується з імені гілки так (так само має робити `:updater`):
1. усі символи, крім `A-Z a-z 0-9 . _ -`, замінюються на `-`, повтори `-` зливаються, `-` на краях прибираються;
2. якщо результат відрізняється від імені гілки, додається `-` і перші 6 символів SHA-256 від імені гілки (щоб `a/b` і `a-b` не зійшлися в один тег);
3. попереду — `dev-`.

Приклад: `main` → `dev-main`; `claude/affectionate-heisenberg-qs33lf` → `dev-claude-affectionate-heisenberg-qs33lf-fdc636`. Точний тег видно в логах job `Plan release` і на сторінці Releases.

- `INSTALL_FAILED_UPDATE_INCOMPATIBLE` — на планшеті та сама програма з іншим підписом (наприклад, debug замість релізу або збірка форку). Видалити: `adb uninstall <applicationId>` (дані програми зникнуть).
- Застосунок заявляє себе домашнім екраном (HOME). Після встановлення Android спитає, який лаунчер використовувати; призначити за замовчуванням можна там же або пізніше скриптом провізіонування (ADR, Р7.8).
- З етапу 2 сервіс **пише** в `/dev/ttyS3` (кадри кожні 200 мс; команди — лише за діями з екрана чи застосунків). Без доріжки вмикайте перемикач «Емулятор (без доріжки)» на головному екрані: сервіс закриває порт і працює з програмною клавіатурою. Debug-збірка стартує в режимі емулятора, реліз — зі справжнім портом. Перемикання дозволене лише, коли полотно стоїть або кадрів немає. Устрій сервісу й рішення — `docs/dev/service.md`.
- Агент `:updater` стан для гейту бере з `ITreadmill` і порт сам не відкриває, поки його тримає сервіс. Лише коли сервіс недоступний або працює на емуляторі — читає порт 4.5 с, лише на читання.

### OTA: перший запуск агента

1. Поставити обидва APK з одного релізу (вище) — вони підписані одним ключем. **Спершу `treadmill-updater.apk`, потім `treadmill-app.apk`**: на Android 6 консоль отримує дозвіл слати агенту «здорова» лише якщо агент уже встановлений (інакше перевстановити консоль).
2. Відкрити «Treadmil OTA» (значок у лаунчері): видно версію агента, встановлену версію консолі, канал і журнал. Збірка з каналу `dev` за замовчуванням читає свою гілку (`dev:<гілка>`), stable — `stable`; змінити можна в полі «канал».
3. Агент перевіряє канал раз на 5 хв (`dev`) або 4 год (`stable`), після перезавантаження і кнопкою «Перевірити зараз». `dev` ставиться сам, коли доріжка стоїть ≥ 3 с або кадрів немає зовсім; `stable` — після кнопки «Встановити (доріжка стоїть)». Будь-яка невизначеність щодо доріжки (порт не відкрився, байти є, а кадрів не розібрано) — оновлення відкладається.
4. Після встановлення консоль має повідомити «здорова» за 3 хв, інакше агент відкочує на попередній APK (`pm install -r -d`) і більше цю версію не ставить. Кнопка «Відкат» робить те саме вручну.
5. «Діагностика TLS (П8)» пише в журнал результат з'єднання з GitHub — лише системним сховищем і з вбудованими коренями.
6. **Агент оновлює й сам себе.** Маніфест містить обидва APK; після застосунку агент тією самою кнопкою пропонує нову версію `treadmill-updater` (на R804: 1084 → 1102 → 1110). adb потрібен лише для першого встановлення.
7. У журналі записано кожен сигнал «здорова», з джерелом: «(консоль)» — від MainActivity, «(сервіс)» — від `:link`; повторний — з приміткою «версію вже зараховано».

**Автооновлення без підтвердження.** Якщо агент — власник пристрою (`adb shell dpm set-device-owner io.github.lakie.treadmill.updater/.agent.AdminReceiver`), він уночі ставить сам через `PackageInstaller`. Умови: вікно 02:00–05:00, полотно стоїть за свіжими кадрами, немає тренування чи програми, ніхто не торкався екрана ≥ 15 хв. Кнопка людини теж ставить тихо. Відкату Android не дає. Подробиці — `docs/dev/auto-update.md`.

Тихе встановлення працює через `su 0 pm install -r` (ADR, Р7.5 a); якщо `su` з застосунку заборонено (П7), системний діалог встановлення з'являється лише після кнопки «Встановити (доріжка стоїть)», з розкладу — тільки запис у журнал. Перед встановленням агент звіряє пакет, versionCode і сертифікат APK з маніфестом і власним сертифікатом. Відомий борг — `docs/dev/known-debt.md`.

## CI і релізи

- `.github/workflows/ci.yml` — на pull request з форків: JVM-тести, збірка `:serial`, `:app`, `:updater` (debug), lint, перевірка підпису релізу одноразовим ключем; debug-APK обох застосунків — артефакт запуску. PR з гілок самого репозиторію перевіряє запуск на push.
- `.github/workflows/release.yml` — на push: той самий CI, потім підпис і реліз:
  - push у гілку зі списку `RELEASE_BRANCHES` (за замовчуванням `main claude/*`) → ковзний pre-release `dev-<гілка>`: на кожен push тег переміщується на новий коміт, реліз і активи оновлюються на місці (реліз ніколи не видаляється, тож збій публікації лишає попередню збірку доступною); інші гілки — лише CI;
  - тег `vX.Y.Z` на коміті з `main` → stable-реліз;
  - активи завантажуються в порядку `treadmill-app.apk`, `treadmill-updater.apk` → `manifest.json.sig` → `manifest.json` (маніфест містить обидва APK, ролі `app` і `updater`);
  - без секретів підпису (свіжий форк) реліз пропускається з повідомленням, workflow зелений. Налаштування секретів, environment і rulesets — `docs/dev/signing.md`.

### Перехід планшета з dev на stable — свідомий downgrade

versionCode зростає з кожним запуском workflow, тож dev-збірки, зібрані після останнього stable, мають більший код. Тому перехід пристрою з каналу `dev` на `stable` — це **явний відкат** (ADR 0001, Р7.3 п.4): `:updater` не поставить старіший код автоматично, лише за дією «відкат». Без `:updater` — через adb: `adb install -r -d treadmill-app.apk` (`-d` дозволяє downgrade; для релізних збірок це має працювати, бо на R804 `ro.debuggable=1`, — перевірити при П7). Дані застосунку при цьому зберігаються, але міграції БД мають бути сумісні назад (Р7.7).
- Власний раннер — `docs/dev/self-hosted-runner.md`.
