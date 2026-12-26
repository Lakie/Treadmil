# Android на консолі R804 — розвідка через adb (2026-12-26)

| Параметр | Значення | Наслідок |
|---|---|---|
| SoC | **Rockchip RK3368** (`ro.board.platform`) | 8 × Cortex-A53; ядро 64-біт, userspace 32-біт (`abilist64` порожній) → збирати `armeabi-v7a` для нативного коду |
| Модель | `R804`, виробник `rockchip`, `rk30sdk` | збігається з шовкографією плати |
| Android | **6.0.1, SDK 23** (MOB30J, збірка 2020-05-04) | `minSdk = 23` для застосунку |
| Тип збірки | **userdebug / test-keys**, `ro.debuggable=1`, `ro.secure=1` | `adb root` має працювати; системні APK підписані відкритими AOSP test-keys → можливий системний застосунок (`android.uid.system`) |
| su | `/system/xbin/su` є; синтаксис Rockchip: `su 0 <cmd>` (не `su -c`) | доступ root з застосунку для `chmod` порту |
| Серійний порт | ще не з'ясовано (`ls /dev/ttyS*` не виконався через zsh-глоб) | очікуємо `/dev/ttyS3` для UART3 |
| Застосунок доріжки | **у /system немає** — був у /data і стертий скиданням | відновлювати нічого; пишемо свій |
| Що є в /system | Launcher3, Settings, Chrome, Gmail, Play Market (Phonesky), GMS, RKUpdateService, RkExplorer, StressTest… | Play Market є — можна ставити допоміжні застосунки |

## Наступні перевірки
1. `adb root` → `id` = root.
2. Порти: `ls -l /dev/ttyS*`, `dmesg | grep tty`, власник/права `/dev/ttyS3`.
3. Розділи: `/dev/block/platform/*/by-name/`, `/proc/partitions` — для повного бекапу.
4. SELinux: `getenforce`.
5. Перевірка лінку з боку планшета: читання `/dev/ttyS3` на 9600 має давати кадри `A5 … CHK`.
