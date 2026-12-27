# :companion-core

Чиста логіка приймача стріму компаньйона (ADR 0001, Р14.3, етап 7), Kotlin/JVM без Android. Використовується модулем `:companion`.

| Файл | Що |
|---|---|
| `TsDemuxer.kt` | потоковий MPEG-TS: PAT/PMT з CRC, PES, PTS, лічильники неперервності, ресинхронізація |
| `H264.kt` | Annex B, розбір SPS (розмір з урахуванням cropping), `VideoGate` — у декодер лише з SPS+PPS+IDR |
| `Audio.kt` | Opus-in-TS, `OpusHead`/csd, ADTS → AudioSpecificConfig, розгортання 33-бітних PTS |
| `StreamDispatcher.kt` | TS → «конфігурація декодера + AU з PTS у мкс» для відео й звуку на спільній шкалі часу |
| `Control.kt`, `Json.kt` | протокол керування v1 ([companion/PROTOCOL.md](../companion/PROTOCOL.md)), мінімальний JSON |
| `Touch.kt` | letterbox (fit), нормалізація дотиків 0..65535, обмеження частоти кадрів дотику |
| `Session.kt` | `LinkHealth` (CONNECTED/STALE/LOST), `ReconnectBackoff`, `AudioRouteController` («один вихід за раз») |
| `AvSync.kt` | `AudioClock` (позиція `AudioTrack` → PTS), `AvSync` (коли показати кадр), `RateMeter` |

Тести: `./gradlew -Ptreadmill.jvmOnly=true :companion-core:test`.

Тестові потоки в `src/test/resources/ts/` записано GStreamer 1.24 (`mpegtsmux alignment=7`, як на Pi):
- `opus.ts` — 176×144, 20 кадрів H.264 (openh264, constrained baseline, GOP 10) + Opus 48 кГц стерео, 20 мс;
- `aac.ts` — те саме з AAC-LC ADTS (`voaacenc`);
- `join-midstream.ts` — запис з `tcpserversink`, у який клієнт під'єднався посеред потоку: спершу P-кадри, IDR пізніше (x264, 320×240).
