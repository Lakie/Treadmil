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
val session = CompanionSession(CompanionConfig(host = "192.168.77.2"))  // порти 5601/5600 типові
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
| `CompanionSession` | з'єднання, декодери, перепідключення. Публічні методи потокобезпечні й не блокують мережею; `stop()` чекає завершення потоків (десятки мс). Колбеки — у головному потоці |
| `CompanionView` | `FrameLayout` із `SurfaceView`: зберігає пропорції (чорні поля), передає дотики, віддає й забирає `Surface` сесії |
| `CompanionConfig` | хост, порти, ім'я клієнта, бажаний режим звуку, тайм-аути, ліміт буфера звуку |
| `CompanionState`, `CompanionStats` | стан для UI і діагностика (для замірів спайку С4) |

**Для оболонки (етап 3).** `CenterContent.CompanionStream` створює одну `CompanionSession` на час життя оболонки, якщо `companion.enabled = true`. `CompanionView` під'єднується, коли центральна область показує компаньйон.
- **Стан `LOST`** — показати «Компаньйон недоступний» (тексти — у специфікації Юксі). Сесія сама продовжує перепідключатися.
- **Доріжка.** Сесія не має доступу до лінку доріжки, тож втрата компаньйона ніколи не зупиняє полотно (ADR 0001, Р1).

## Ліцензії

Залежностей, крім `:companion-core` і платформи Android, немає. Kotlin stdlib — Apache 2.0. GStreamer, PipeWire і Chromium працюють лише на Pi, у APK їх немає.

## Перевірка

- `./gradlew -Ptreadmill.jvmOnly=true :companion-core:test` — логіка;
- CI: `:companion:assembleDebug :companion:lintDebug :companion-demo:assembleDebug :companion-demo:lintDebug`;
- на залізі: [docs/hardware/companion/spike-c4.md](../docs/hardware/companion/spike-c4.md).
