# :companion — приймач стріму компаньйона на R804

Модуль Android-бібліотеки (minSdk 23), етап 7 (ADR 0001, Р14.3). Тека — `companion-android/`, бо `companion/` займає образ Raspberry Pi. Логіка без Android винесена в [`:companion-core`](../companion-core/README.md) і має JVM-тести. Протокол описано в [companion/PROTOCOL.md](../companion/PROTOCOL.md).

> У `:app` модуль **не інтегровано**: оболонку з `CenterContent` робить етап 3. Для спайку С4 є окремий debug-APK `:companion-demo`. **На R804 не перевірено.**

## Що робить

- **Відео.** TCP :5600 → MPEG-TS → H.264 → `MediaCodec` (апаратний декодер RK3368) → `Surface` нашого `SurfaceView`.
  - Декодер отримує дані лише з IDR. Якщо декодер не встигає, приймач пропускає кадри до наступного IDR, а не накопичує чергу.
- **Звук.** Opus (або AAC) → `MediaCodec` → `AudioTrack` (`USAGE_MEDIA`: динаміки консолі або BT, спарений з R804).
  - Якщо в треку понад 150 мс звуку, зайве відкидається.
  - Кадр показується за звуковим годинником (`AudioTrack.getTimestamp`), тож картинка чекає на звук, у тому числі коли BT на R804 додає затримку.
  - Без звуку кадр показується одразу після декодування.
- **Режим звуку** «один вихід за раз». `AudioTrack` грає лише тоді, коли Pi підтвердив режим `console`. Після перепідключення бажаний режим запитується знову.
- **Дотики.** `MotionEvent` → повний набір пальців, нормалізованих до кадру з урахуванням полів → канал керування :5601. Зміни набору пальців ідуть одразу, рухи — не частіше ніж раз на 16 мс.
- **З'єднання.**
  - `ping` кожні 500 мс; стан `CONNECTING / CONNECTED / STALE / LOST`.
  - Автоперепідключення з паузою 0.25 → 5 с.
  - Обрив будь-якого з двох з'єднань → перепідключення обох.
- **Ліміт затримки** (ціль ≤ 200 мс від Pi до екрана):
  - TCP без Nagle, без jitter-буфера;
  - відео-PES віддається декодеру, щойно він повний;
  - `KEY_PRIORITY=0`, `low-latency`, де декодер це підтримує.

## API

```kotlin
// В одному процесі (demo, тести). Продукт — через CompanionClient, див. «Окремий процес».
val session = CompanionSession(CompanionConfig(host = "192.168.77.2", token = "…"))  // порти 5601/5600 типові
session.addListener(object : CompanionSession.Listener {
    override fun onState(state: CompanionState) { /* link, videoWidth/Height, audioRoute, btAvailable, audioError */ }
    override fun onStats(stats: CompanionStats) { /* fps, кбіт/с, RTT, буфер звуку, відкинуті кадри */ }
})
session.start()

companionView.attach(session)        // CompanionView у центральній області (CenterContent.CompanionStream)
session.setAudioRoute(AudioRoute.COMPANION_BT)   // налаштування «Звук компаньйона»
session.sendKey(CompanionKey.BACK)               // кнопки «Назад» / «Додому» на нашій панелі
session.openUrl("https://www.youtube.com/")

companionView.detach()
session.stop()
```

| Клас | Призначення |
|---|---|
| `CompanionClient` | **для `:app`**: керування приймачем у процесі `:companion` (див. нижче) |
| `CompanionService` | хост у процесі `:companion`: сесія + вікно поверх центральної області |
| `CompanionSession` | з'єднання, декодери, перепідключення. Публічні методи потокобезпечні й не чекають мережі. `stop()` повертається одразу: синхронно звільняється лише `Surface`, потоки завершуються у фоні. Кожен `start()` отримує власні потоки, демультиплексор і декодери. Колбеки приходять у головному потоці |
| `CompanionView` | `FrameLayout` із `SurfaceView`: зберігає пропорції (чорні поля), передає дотики, віддає й забирає `Surface` сесії |
| `CompanionConfig` | хост, порти, ім'я клієнта, бажаний режим звуку, тайм-аути, ліміт буфера звуку |
| `CompanionState`, `CompanionStats` | стан для UI і діагностика (для замірів спайку С4) |

## Окремий процес `:companion` (як вбудовувати в `:app`)

Рішення координатора: приймач працює в окремому процесі. Дефект декодера чи розбору потоку не може вбити ні процес UI, ні `:link`.

- Маніфест бібліотеки оголошує `CompanionService` з `android:process=":companion"` і дозвіл `SYSTEM_ALERT_WINDOW`. Обидва потрапляють в `:app` через злиття маніфестів, нічого дописувати не треба.
- Сервіс тримає `CompanionSession` і `CompanionView` у власному **вікні поверх** (`TYPE_PHONE` на API 23), розміщеному точно над центральною областю. `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`: дотики поза вікном ідуть оболонці, клавіатура лишається в оболонці. `Surface` створюється і живе в процесі `:companion`.
- `:app` керує ним через `CompanionClient` (Messenger, без AIDL). Він не завантажує декодери в процес UI:

```kotlin
val client = CompanionClient(context) { state, overlayDenied -> /* стан для панелі; overlayDenied → підказка */ }
client.connect(CompanionConfig(host = "192.168.77.2", token = tokenFromSettings, audioRoute = savedRoute))
// коли CenterContent показує компаньйон: екранні координати центральної області
val loc = IntArray(2); centerView.getLocationOnScreen(loc)
client.show(loc[0], loc[1], centerView.width, centerView.height)
client.hide()                          // інша вкладка центру; сесія живе далі (звук теж)
client.setAudioRoute(AudioRoute.COMPANION_BT); client.sendKey(CompanionKey.BACK); client.openUrl(url)
client.disconnect()                    // вимкнути компаньйон зовсім
```

- **Падіння `:companion`.** Android перезапускає зв'язаний сервіс, і `CompanionClient` сам повторно надсилає конфігурацію, режим звуку й положення вікна.
- **Дозвіл на вікно поверх** (app-op на API 23) видає провізіонування: `adb shell appops set <пакет> SYSTEM_ALERT_WINDOW allow`. Без нього `show()` нічого не відкриває, і стан приходить з `overlayDenied = true`.
- **Зміна розміру центральної області** (панель сховано чи показано) — повторний `show(...)` з новими координатами.
- `CompanionSession` / `CompanionView` напряму (в одному процесі) лишаються для `:companion-demo` і тестів. У продукті — лише через `CompanionClient`.

**Для оболонки (етап 3).** `CenterContent.CompanionStream` створює один `CompanionClient` на час життя оболонки, якщо `companion.enabled = true`. `show()` / `hide()` викликаються, коли центральна область показує компаньйон або ховає його.
- **Стан `LOST`** — показати «Компаньйон недоступний» (тексти — у специфікації Юксі). Сесія сама продовжує перепідключатися.
- **Доріжка.** Сесія не має доступу до лінку доріжки, тож втрата компаньйона ніколи не зупиняє полотно (ADR 0001, Р1).

## Ліцензії

Залежностей, крім `:companion-core` і платформи Android, немає. Kotlin stdlib — Apache 2.0. GStreamer, PipeWire і Chromium працюють лише на Pi, у APK їх немає.

## Перевірка

- `./gradlew -Ptreadmill.jvmOnly=true :companion-core:test` — логіка;
- CI: `:companion:assembleDebug :companion:lintDebug :companion-demo:assembleDebug :companion-demo:lintDebug`;
- на залізі: [docs/hardware/companion/spike-c4.md](../docs/hardware/companion/spike-c4.md).
