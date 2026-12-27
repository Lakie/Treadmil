# Експорт історії, ContentProvider і broadcast-події (етап 5)

Архітектура — ADR 0001: Р5 (публічний інтерфейс), Р8 (зберігання), Р9 (експорт і синхронізація), Р11 (етап 5).
Тут — як це зроблено, які рішення прийнято під час реалізації і що потрібно від замовника для Google Health.

## Будова

| Де | Що |
|---|---|
| `:export` (JVM, тести) | `ExportSession`/`ExportSample` — модель без даних профілю; `TcxWriter`, `CsvWriter`, `ExportFormat` (імена файлів); `ExportText` — час і числа без локалі й без `java.time`; `HistorySchema` — схема БД і міграції; `HistoryContract` + `HistoryQueries` — контракт і безпечні запити провайдера; `HistorySink`, `HealthSink`, `SinkResult` |
| `:console-core` | `Sample.distanceMeters`; `ConsoleEventDetector` — події з кадрів |
| `:api` | `TreadmillEvents` — дії, дозвіл і extras broadcast-подій |
| `:app` `export/` | `FileSink` (Download/Treadmil), `StoragePermission`, `Exports` (експорт, «Поділитися», автоекспорт), `ShareProvider` (`content://` для «Поділитися»), `HistoryProvider` |
| `:app` UI | Історія › тренування: «Експорт», «Поділитися». Налаштування › Експорт: автоекспорт |

Жоден із цих шляхів не шле команд доріжці: лише читання історії й кадрів.

## Формати

- **TCX v2** — `Activity Sport="Running"`, одне коло (`TriggerMethod=Manual`), трек без `Position`. У точці: `Time` (UTC), `AltitudeMeters`, `DistanceMeters`, `HeartRateBpm` (лише якщо пульс > 0: у схемі `Value` ≥ 1), швидкість у `ns3:TPX/Speed` (м/с, `ActivityExtension/v2`). У колі: час, дистанція, `MaximumSpeed`, калорії (≤ 65 535), середній і максимальний пульс, `ns3:LX/AvgSpeed`.
  - **Нахилу в TCX немає.** `AltitudeMeters` — накопичений «віртуальний» підйом від нахилу (від 0 м), щоб сервіси показали набір висоти. Вимикається `TcxWriter.Options(virtualAltitude = false)`.
  - Без імені профілю, ваги, віку й пристрою.
- **CSV** (RFC 4180, CRLF): `elapsed_s,time_utc,speed_kmh,incline_percent,heart_rate_bpm,distance_m`. Десятковий роздільник — завжди крапка, час — UTC. Порожній пульс — пульсу не було.
- **GPX не робимо:** без координат він майже нічого не дає, а координати вигадувати не можна.
- **FIT не робимо.** Офіційний FIT SDK від Garmin поширюється за власною ліцензією FIT Protocol License, а не Apache, MIT чи BSD. Підтримуваних JVM-бібліотек FIT з такою ліцензією і без зайвих залежностей немає. Власний кодувальник FIT (CRC, визначення повідомлень, профіль) — окрема задача; TCX приймають Strava, Garmin Connect, TrainingPeaks, Runalyze.
- **Час і числа.** `ExportText` рахує дату алгоритмом «days from civil», без `java.time` (на API 23 його немає) і без `String.format` (локаль дає «5,0» або інші цифри). Тести порівнюють з `java.time` на всьому діапазоні й перевіряють uk, de, ar і hi з деванагарі. Імена файлів — місцевий час старту (`treadmill-2026-12-27_0930.tcx`): зсув береться з `TimeZone.getOffset(момент старту)`, тож з урахуванням літнього часу.
- **Перевірка TCX.** Повну схему Garmin (`TrainingCenterDatabasev2.xsd`) у репозиторій не копіюємо: ліцензія Garmin, а з CI сайт недоступний. Тести валідують файл проти власної підмножини схеми `export/src/test/resources/tcx-v2-subset.xsd` (порядок елементів, кратності, межі значень) і перевіряють структуру через DOM. Перевірка проти повної схеми — вручну: `xmllint --noout --schema TrainingCenterDatabasev2.xsd file.tcx`.

## Семпли в БД (додаткова таблиця, `user_version` = 1)

- До етапу 5 семпли жили в пам'яті сесії, а при збереженні писалися текстом у `workout.samples` (`сек:швидкість:нахил:пульс;…`), **без дистанції**.
- Тепер є таблиця `workout_sample (workout_id, second, speed_tenths, incline, hr, distance_m)` з первинним ключем `(workout_id, second)` і `ON DELETE CASCADE`. Тренування і його семпли пишуться однією транзакцією.
- **Безпечний відкат (Р7).** `user_version` лишається **1**: таблиця додаткова, тож збірка етапу 3 відкриває базу без змін і просто її не бачить. `workout.samples` і далі пишеться у форматі v1 (графіки в старій збірці на місці). Каскадне видалення працює і там: зовнішні ключі вмикала й стара збірка.
- **`HistorySchema.ensureSamples`** викликається з `onOpen` на кожному відкритті, в одній транзакції. Він робить `CREATE TABLE IF NOT EXISTS` і переносить семпли лише тих тренувань, яких ще немає в таблиці: записаних до етапу 5 або старою збіркою після відкату. Рядки вставляються одним `SQLiteStatement`. Дистанція в перенесених записах — NULL; при експорті її оцінює `ExportSession.samplesWithDistance()` інтегруванням швидкості з масштабуванням до підсумкової дистанції.
- **Dev-бази з `user_version = 2`** (перші збірки етапу 5) мають ту саму схему. `onDowngrade` нічого не робить, а `SQLiteOpenHelper` сам ставить версію 1. На майбутнє `onDowngrade` теж без дій, тож відкат не падає на «Can't downgrade».
- **Перше відкриття — у фоні:** `HistoryProvider.onCreate` (найраніша точка процесу) запускає `ConsoleDb.warmUp`. Якщо UI звернеться раніше, він дочекається того самого відкриття.
- **Тест** на JVM зі справжнім SQLite (`org.xerial:sqlite-jdbc`, Apache 2.0, лише `testImplementation`) і з емуляцією `SQLiteOpenHelper`. Ланцюжок: база збірки етапу 3 → нова збірка → знову стара (без винятку, пише своє тренування, видаляє інше) → нова переносить лише нове і не дублює при повторному відкритті. Окремо: dev-база v2 → 1 → стара збірка; свіжа схема дорівнює оновленій старій; каскадне видалення.

## Експорт у файл і «Поділитися»

- **«Експорт»** на сторінці тренування в Історії пише TCX і CSV у `Download/Treadmil/`. Файли не перезаписуються (`…-2.tcx`), пишуться через тимчасовий файл і перейменування, потім `MediaScannerConnection`, щоб їх було видно через USB (MTP).
- **Дозвіл `WRITE_EXTERNAL_STORAGE`** (targetSdk 23 — runtime) просимо лише з дотику «Експорт» або перемикача автоекспорту. Відмова — підказка, де ввімкнути дозвіл.
- **«Поділитися»** → вибір TCX або CSV → файл у `cache/share/` → `ACTION_SEND` з `content://<appId>.share/share/<ім'я>` і `FLAG_GRANT_READ_URI_PERMISSION` (тимчасовий дозвіл лише вибраному застосунку). Дозвіл на сховище не потрібен. Файли старші за добу прибираються.
- **`ShareProvider` замість `androidx.core.content.FileProvider`.** У проєкті немає жодної androidx-залежності, версії закріплені (Р2), а перевірити сумісність androidx з Kotlin 2.2.21 і minSdk 23 локально не можна. Свій провайдер — ~70 рядків: не експортується, лише читання, лише `cache/share/` з безпечним іменем і перевіркою канонічного шляху.
- **Автоекспорт** (Налаштування › Експорт) — **вимкнено за замовчуванням**. Під перемикачем попередження: файли з пульсом і тренуваннями потрапляють у загальну теку Download, і їх можуть прочитати інші застосунки. Увімкнений — після збереження тренування профілю пише TCX і CSV у ту саму теку. Якщо дозвіл відкликали, автоекспорт мовчки пропускається (запис у лог) і сам дозволу не просить.

## ContentProvider історії (Р5)

Authority `<applicationId>.history`, лише читання: `insert`/`update`/`delete` → `UnsupportedOperationException`, тож `writePermission` не потрібен.

| URI | Що |
|---|---|
| `content://<authority>/workouts` | тренування, за замовчуванням новіші першими |
| `content://<authority>/workouts/<id>` | одне тренування |
| `content://<authority>/workouts/<id>/samples` | семпли 1 Гц |
| `content://<authority>/profiles` | лише `_id` і `name` |

Колонки — `HistoryContract`. Параметр `?limit=N` (1…100 000).

**Дозвіл `READ_HISTORY` — `signature`.** ADR Р5 прямо каже «для наших застосунків і адаптерів, доступ за підписом», а Р9 — «для наших застосунків — ContentProvider». Пульс і тренування — персональні дані, які за правилами проєкту виходять назовні лише з явної дії людини, а `dangerous`-дозвіл означав би, що будь-який застосунок отримує всю історію одним діалогом. Крім того, власні `dangerous`-дозволи на Android 6 мають ту саму проблему порядку встановлення, що й `TREADMILL_ADMIN`. **Відкрити історію стороннім застосункам** (дозвіл `dangerous` або згода на нашому екрані, як для керування) — окреме рішення архітектора й замовника. Питання записано нижче.

Оскільки дозвіл оголошує `:app`, наш застосунок, встановлений раніше за `:app`, його не отримає. Для агента OTA це неважливо: історія йому не потрібна.

**Без SQL-ін'єкцій.** `HistoryQueries.build` приймає лише:
- projection — відомі колонки (без `*`, виразів, підзапитів);
- selection — `колонка оператор ?` через `AND` (`= == != <> < <= > >=`, `IS [NOT] NULL`), значення тільки через `selectionArgs`, кількість `?` = кількість аргументів;
- sortOrder — `колонка [ASC|DESC]` через кому.

Решта — `IllegalArgumentException`. Тести перевіряють на справжньому SQLite спроби `OR 1=1`, `; DROP`, `UNION`, підзапити, коментарі, `LIKE`, `IN`, лапки й «ворожі» значення аргументів.

```kotlin
// Клієнт (наш застосунок, підписаний тим самим ключем):
// <uses-permission android:name="io.github.lakie.treadmill.permission.READ_HISTORY"/>
val uri = Uri.parse("content://io.github.lakie.treadmill.history/workouts?limit=20")
contentResolver.query(uri, arrayOf("_id", "started_at", "distance_m"), "profile_id = ?", arrayOf("1"), "started_at DESC")
```

## Broadcast-події (Р5)

| Дія | Коли | Extras |
|---|---|---|
| `io.github.lakie.treadmill.event.WORKOUT_STARTED` | початок сесії запису (перший кадр руху) | `time` |
| `…event.WORKOUT_ENDED` | кінець сесії (спокій після стопу) | `time`, `workoutId` — якщо тренування збережено |
| `…event.KEY_REMOVED` | ключ вийнято (раз на виймання) | `time` |
| `…event.LINK_LOST` | зв'язок з клавіатурою зник після того, як був; також падіння сервісу | `time` |

- Дозвіл отримувача `<applicationId>.permission.RECEIVE_EVENTS` — **`normal`**: у подіях немає персональних даних і значень телеметрії, а телеметрія в реальному часі вже доступна за `READ_TREADMILL` (normal).
- Події шле **головний процес консолі**: там живуть запис сесії й історія, тож `workoutId` відомий одразу після збереження. Якщо процес перезапустився посеред бігу, `WORKOUT_STARTED` може прийти вдруге (записано в KDoc `TreadmillEvents`).
- `ConsoleEventDetector` (`:console-core`) з тестами: лише переходи, кожна подія — один раз.

## Google Health — що потрібно від замовника

Реалізовано лише інтерфейс `HealthSink` (`:export`). Мережевого коду немає.

### Варіанти на Android 6

| Варіант | Стан |
|---|---|
| **Health Connect** | Недоступний: застосунок Health Connect працює лише на Android 9 (API 28)+ з Google Play services, SDK — від API 26. R804 — API 23. |
| **Google Fit REST API** | Застарілий: Google підтримує Fit API лише до кінця 2026 року. Для R804 він уже не має сенсу (рішення 9 — без Fit). |
| **Google Health API (REST)** | Рекомендована Google заміна для хмарних інтеграцій (і для Fitbit Web API). Тренування пишуться як data point типу exercise (`POST …/dataPoints`, підсумки — у `metricsSummary`). Область запису — `https://www.googleapis.com/auth/googlehealth.activity_and_fitness.writeonly`. Сторінка документації суперечлива щодо операцій exercise: англійська версія не показує create, інші мовні — показують. **Перевірити на початку реалізації.** Чи можна записати детальні ряди (пульс, швидкість), а не лише підсумок, — теж не підтверджено. |
| **Strava API / власний сервер** | Через той самий `HistorySink` (Р9). TCX уже є — Strava приймає його завантаженням. |

### Що потрібно від замовника

1. **Проєкт у Google Cloud** на ім'я замовника (окремо тестовий і робочий) з увімкненим Google Health API.
2. **OAuth-клієнт.** Тип для «встановленого застосунку» з PKCE і редиректом через системний браузер (Chrome на R804). Client ID можна тримати в репозиторії (для нативних клієнтів він не секрет). **Client secret, якщо Google його видасть, — лише в секретах CI**, у репозиторій не потрапляє.
3. **Екран згоди OAuth:** назва, політика конфіденційності (публічний URL), контакт. Поки застосунок неверифікований — режим тестування з переліком тестових акаунтів (до 100 користувачів).
4. **Верифікація застосунку.** Більшість областей Google Health API — restricted. Публічне використання (зокрема іншими власниками R804, етап 6) потребує верифікації Google, розкриття в самому застосунку і щорічної перевірки безпеки CASA (оцінювач — орієнтовно $500–4 500 на рік). **Рішення замовника:** лишаємось у тестовому режимі для власних акаунтів чи проходимо верифікацію.
5. **Рішення щодо Google-акаунта на R804** з відкритим su (ADR, ризик 12): токен оновлення в Keystore застосунок з root усе одно може дістати.

### Вимоги до реалізації (наступний крок етапу 5)

`:sync-google-health` — `HealthSink`, OAuth через системний браузер з PKCE. Токен оновлення — в Android Keystore, не в логах і не в prefs відкритим текстом. Вхід і вихід — лише дією людини, вихід відкликає токен. TLS — через вбудовані корені, як OTA (на Android 6 немає ISRG Root X1). Черга `sync_outbox` (Р9) з повторами, коли є мережа.

Джерела: [Google Health API — Workouts](https://developers.google.com/health/data-types/workouts), [App verification](https://developers.google.com/health/app-verification), [Setup](https://developers.google.com/health/setup), [Health Connect — architecture](https://developer.android.com/health-and-fitness/health-connect/architecture), [Google Fit Migration FAQ](https://developer.android.com/health-and-fitness/health-connect/migration/fit/faq), [Health & Fitness newsletter](https://developers.google.com/health/newsletters).

## Питання до архітектора

1. Відкривати історію стороннім застосункам? Варіанти: `dangerous` `READ_HISTORY` (системний діалог) або згода на нашому екрані з прив'язкою до пакета й сертифіката, як для керування. Зараз — `signature` за Р5.
2. Віртуальна висота в TCX увімкнена за замовчуванням. Якщо сервіси показуватимуть «підйом» на біговій доріжці як дивний, вимкнемо.
