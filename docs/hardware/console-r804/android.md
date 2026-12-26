# Android на консолі R804 — розвідка через adb (2026-12-26)

| Параметр | Значення | Наслідок |
|---|---|---|
| SoC | **Rockchip RK3368** (`ro.board.platform`) | 8 × Cortex-A53; ядро 64-біт, userspace 32-біт (`abilist64` порожній) → збирати `armeabi-v7a` для нативного коду |
| Модель | `R804`, виробник `rockchip`, `rk30sdk` | збігається з шовкографією плати |
| Android | **6.0.1, SDK 23** (MOB30J, збірка 2020-05-04) | `minSdk = 23` для застосунку |
| Тип збірки | **userdebug / test-keys**, `ro.debuggable=1`, `ro.secure=1` | `adb root` має працювати; системні APK підписані відкритими AOSP test-keys → можливий системний застосунок (`android.uid.system`) |
| su | `/system/xbin/su` є; синтаксис Rockchip: `su 0 <cmd>` (не `su -c`) | доступ root з застосунку для `chmod` порту |
| Серійний порт | **`/dev/ttyS3` = UART3 (TX3/RX3) — підтверджено 2026-12-26**: 264 байти за 2 с, кадри `a5 … a5` | застосунок читає/пише `/dev/ttyS3` 9600 8N1 |
| Застосунок доріжки | **у /system немає** — був у /data і стертий скиданням | відновлювати нічого; пишемо свій |
| Що є в /system | Launcher3, Settings, Chrome, Gmail, Play Market (Phonesky), GMS, RKUpdateService, RkExplorer, StressTest… | Play Market є — можна ставити допоміжні застосунки |

## Наступні перевірки
1. `adb root` → `id` = root.
2. Порти: `ls -l /dev/ttyS*`, `dmesg | grep tty`, власник/права `/dev/ttyS3`.
3. Розділи: `/dev/block/platform/*/by-name/`, `/proc/partitions` — для повного бекапу.
4. SELinux: `getenforce`.
5. Перевірка лінку з боку планшета: читання `/dev/ttyS3` на 9600 має давати кадри `A5 … CHK`.

## Результати другої перевірки (adb root)
- `adb root` працює (`uid=0`), `su 0 id` теж. **SELinux: Permissive.**
- Порти:
  ```
  crw-rw---- bluetooth net_bt_stack 4,64 ttyS0   ← Bluetooth
  crwxrwxrwx system    system       4,65 ttyS1
  crw-rw---- bluetooth net_bt_stack 4,66 ttyS2   ← Bluetooth
  crwxrwxrwx system    system       4,67 ttyS3   ← найімовірніше UART3 (TX3/RX3)
  crwxrwxrwx system    system       4,68 ttyS4
  ```
  ttyS1/3/4 мають права 777 → **звичайний застосунок може відкрити порт без root.** Хтось (штатна прошивка) свідомо відкрив їх.
- eMMC 7.6 ГБ (`mmcblk0`), розділи (by-name): uboot p1, trust p2, misc p3, resource p4, kernel p5, boot p6, recovery p7, **backup p8 (112 МБ)**, cache p9, kpanic p10, system p11 (1.7 ГБ), metadata p12, baseparamer p13, **radical_update p14 (64 МБ, нестандартний)**, userdata p15 (5.2 ГБ).
- `/data` зайнято **4.9 з 5.0 ГБ** — після «скидання» там лишилось багато даних.
- `/data/app`: Chrome, Play, Amazon Video, Facebook, Netflix, Spotify, Twitter, YouTube, Files Archiver, **`com.kinomap.training`**. Штатного застосунку доріжки немає.

## Зачіпки для пошуку штатного ПЗ / протоколу команд
1. **Kinomap (`com.kinomap.training`).** Hammer для Q.Vadis 10.0 розповсюджує спеціальну збірку «Kinomap API» (стаття підтримки 75000115807). Якщо встановлено саме її — в APK може бути драйвер послідовного порту консолі з командами планшет → клавіатура. Витягти: `adb pull /data/app/com.kinomap.training-1/base.apk`, розібрати jadx, шукати `ttyS`, `SerialPort`, `0xA5`.
2. **Розділ `radical_update` (p14)** — нестандартний для Rockchip, можливо, пакет оновлення від виробника консолі (з застосунком).
3. **Розділ `backup` (p8)** — у Rockchip іноді зберігає копію образу прошивки.
4. **`/data` (4.9 ГБ)** — залишки: `/data/dalvik-cache` (скомпільовані копії старих застосунків), `/data/data`, `/data/media`.

## Повний бекап eMMC (2026-12-26)
- Зроблено `tools/r804-backup/backup.sh`: 117 шматків × 64 МБ, без повторів.
- `r804-mmcblk0.img`, 7 818 182 656 байт, SHA-256 `cdef351180baac4446bea2c4cd6039f0f1ef31e90f973219204be686c4f0276e`.
- Зберігається у замовника (`~/r804-backup`), у репозиторій не кладемо.
- Відновлення (лише за потреби, з adb root): записати образ назад на `/dev/block/mmcblk0` — команди дамо окремо, коли знадобиться.

## Третя перевірка (2026-12-26)
- Екран: `wm size` 1920×1080, `wm density` 160.
- `/data`: app 4.4 ГБ, media 4.4 ГБ, data 1.0 ГБ, dalvik-cache 0.5 ГБ (у dalvik-cache лише системні).
- **Знахідка:** `/sdcard/Download/treadmill-hk-v1.5.3-pause.zip` (7.35 МБ, 2026-04-23) та `/data/media/0/treadmill-hk-v1.5.3-pause.apk` (16.5 МБ), тека `preInstall` (2026-04-23). Кандидат на штатний/близький застосунок доріжки — розібрати.
- `radical_update.img`/`backup.img` вийшли порожніми: шляху `/dev/block/by-name` немає (символьні посилання лежать у `/dev/block/platform/*/by-name`). Не критично — розділи є в повному образі (p14, p8).
