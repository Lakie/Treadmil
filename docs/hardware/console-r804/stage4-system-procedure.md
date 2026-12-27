# Етап 4: зміни `/system` на R804 — письмова процедура з відкатом

- Статус: **процедура, нічого не виконано.** П4 зібрано 2026-12-27 повністю, разом з П4-9 (перезавантаження) і П4-16 (Loader) — `stage4-p4-output.md`. Адресацію Loader підтверджено **лише для читання** (`LBA_loader = LBA_android − 8192`); запис через Loader не перевірено, тож рівень 3 відкату не підтверджено — розділ 7.
- **Виконання — лише окремим рішенням замовника**, після рев'ю цього документа. ADR 0001 вимагає цю процедуру до виконання (Р11 етап 4, «Вето»).
- **Рішення замовника (2026-12-27): порт `ttyS3` поки не закриваємо, root не закриваємо.** Етап 4 — **лише З1** (агент як priv-app, спосіб b). З2 (варіанти A і B) і З3 описано на майбутнє і в цей етап не входять.
- Дата: 2026-12-27. Джерела: ADR 0001 (Р7.5, Р7.8, Р11, Р12.2), `docs/dev/known-debt.md`, `android.md`, `android-upgrade.md` §3.1, `tablet-run-2026-12-27/`, `stage4-p4-output.md`.
- Позначка **[?]** — не перевірено на R804. Біля кожної такої позначки є команда для перевірки.

## 0. Результати П4 (2026-12-27) і що з них випливає

| Що | Результат | Наслідок |
|---|---|---|
| dm-verity | `ro.boot.veritymode` порожній, `/dev/block/dm-*` немає, `/verity_key` немає, у fstab для `/system` — `wait,resize,check`, без `verify` | remount `/system` у rw можливий без `disable-verity` |
| `/system` | ext4, `ro`, з `…/by-name/system`; вільно 455 МБ | місця вдосталь |
| Розділи | `BN=/dev/block/platform/ff0f0000.rksdmmc/by-name`; `boot` = p6, початок 106496, 65536 секторів (32 МБ); `system` = p11, початок 737280, 3563520 секторів; `kernel` = p5; `recovery` = p7 | конкретні значення підставлено в кроки 1 і 7 |
| `0777` на `ttyS3` | задає **лише** `/ueventd.rk30board.rc:57` (`/dev/ttyS3 0777 system system`); у `init*.rc` і `/system/**/*.sh` про `ttyS3` нічого немає | варіант A (хук) був би дієвим; не виконується за рішенням замовника |
| Хук | `service flash_recovery /system/bin/install-recovery.sh` (`class main`, `oneshot`) є в `/init.rc:691`; самого `install-recovery.sh` немає | місце для хука вільне (на майбутнє) |
| Формат `boot` | **`KRNL`** (Rockchip): `4b52 4e4c` + довжина LE `0x001bbc6c` + gzip. `kernel` теж `KRNL` | для варіанта B — шлях `KRNL` (розділ 6.2) |
| Інструменти | `restorecon` (toybox), `log` (toolbox), `md5sum`, `sha1sum`, `stat`, `cpio`; **`sha256sum` немає** | на пристрої — `md5sum`/`sha1sum`; SHA-256 рахуємо на Mac |
| Пакети | консоль `userId=10071`, агент `userId=10064`, обидва `versionCode=1084` у `/data/app`; `OTA_SIGNAL` і `TREADMILL_ADMIN` видано | крок 3 видаляє агента з `/data` |
| Бібліотека агента | `lib/armeabi-v7a/libtreadmill_serial.so` — `Stored` (без стиснення) | Android 6 може взяти її прямо з APK; копію в `lib/arm/` все одно кладемо |
| priv-app | теки `root root 0755`, мітка `u:object_r:system_file:s0` | очікувана мітка нашої теки після `restorecon` |
| su | `-rwsr-sr-x root root`, рядки AOSP su: `not allowed`, `usage: su [UID[,GID[,GID2]...]] [COMMAND [ARG...]]`; з uid застосунку — `not allowed` (П7) | **su — AOSP-шний, пускає лише root і shell.** Ризик Р12.2 зменшено (ADR оновлено) |
| Platform-сертифікат (П4-15) | `Owner` як у AOSP test-key, але SHA-256 `2D:37:0C:21:…:7D:35:22` ≠ AOSP `platform.x509.pem` (`android-6.0.1_r81`) `C8:A2:E9:BC:…:19:2A:B8` | **не test-key**: підписатися platform-ключем не можна. Критерій П4-15 — лише за відбитком |
| md5 до і після перезавантаження (П4-9) | `boot` `557a00561722cad25f0750e9db13b8f1` — **збігається**. `system` `48bf489fcde54e78887fdf1342ca66ab` → `2a8e7c83bda25514cdb9fb298c582fb2` — **різниться**: 8 байтів, усі в суперблоці ext4 (байти 1024–2047: час монтування і запису, лічильник монтувань 184→187, `kbytes_written`). dmesg: `resize2fs` «Nothing to do», коротке монтування, `e2fsck` «clean» (прапорці fstab `resize,check`) | md5 усього `system` — не критерій. Порівнюємо `system` **без байтів 1024–2047** (команди нижче) або файлами |
| Loader (П4-16 і «Адресація Loader») | `adb reboot loader` → `rkdeveloptool ld` = `Loader` (кнопка `UPD` не потрібна). `rfi`: 7456 МБ, 15269888 секторів. `rl 106496 64` → нулі (це Android-LBA 114688, у бекапі там нулі). **`rl 98304 64` → `KRNL`, md5 `1c602059…19d4` = бекап LBA 106496**; `rl 729088 64` = бекап LBA 737280, крім 9 байтів суперблоку (1024–2047). `rd` працює, Android за 28 с, md5 `boot` збігається. **`rcb` → `Read capability Fail!`, після неї `rl` і `rd` зависли** | **для читання `LBA_loader = LBA_android − 8192` (0x2000).** Для `wl` зсув **не перевірено**: будь-який `wl` заборонено. `rcb` не використовувати |
| Автозапуск після перезавантаження | `:link` і агент стартують самі (`BootReceiver`); **консоль як HOME — ні**: Android показує вибір домашнього екрана, бо типового не задано | у коді (передано окремо); у провізіонуванні — вибрати «Treadmil» → «Завжди» |

Критерії Go: 1, 2, 3, 5 — виконано; 4 — виконано з поправкою: `boot` стабільний, `system` стабільний **без суперблоку** (байти 1024–2047).

**Порівняння `system` без суперблоку.** Однаково на планшеті й на Mac — md5 усього розділу, крім байтів 1024–2047:
```sh
# планшет (sha256sum немає, тому md5):
adb shell "su 0 sh -c '(dd if=$BN/system bs=1024 count=1; dd if=$BN/system bs=1024 skip=2) 2>/dev/null | md5sum'"
# Mac, з образу розділу (крок 1):
(dd if="$B/system.img" bs=1024 count=1; dd if="$B/system.img" bs=1024 skip=2) 2>/dev/null | md5      # Linux: md5sum
```
Якщо md5 різняться, показати, де саме (потрібна копія розділу з планшета, ~1,7 ГБ):
```sh
adb exec-out "su 0 dd if=$BN/system bs=1048576 2>/dev/null" > now-system.img      # розмір має бути 1824522240
cmp -l "$B/system.img" now-system.img | awk '{o=$1-1; if (o<1024 || o>2047) {bad++; if (bad<=20) print "поза суперблоком: байт", o}} END {print (bad ? "РІЗНИЦЯ поза суперблоком: " bad " байтів" : "OK: різниця лише в суперблоці (1024–2047)")}'
```
`cmp -l` друкує номери байтів з 1, тому `o=$1-1`.

## 1. Що змінюємо і навіщо

| # | Зміна | Де | Навіщо | Відкат |
|---|---|---|---|---|
| З1 | Агент `:updater` як priv-app (спосіб b, Р7.5) | `/system/priv-app/TreadmillUpdater/` | тихе встановлення OTA без діалогу і без su. П7 = FAIL: `su 0` з uid застосунку заборонено, тож спосіб a неможливий | видалити теку, перезавантажити |
| З2 *(на майбутнє, не в етапі 4)* | Звуження прав `/dev/ttyS3` з `0777` до `0660 <uid консолі>:<uid агента>` | варіант A: `/system/bin/install-recovery.sh` (лише `/system`); варіант B: ramdisk розділу `boot` | застосунок без root не відкриває порт доріжки (Р7.5, Р12.2 п.3) | варіант A — прибрати скрипт; B — записати назад бекап `boot` |
| З3 *(окремим рішенням)* | Вимкнути «Невідомі джерела» | `settings secure install_non_market_apps = 0` | менше сторонніх APK (Р12.2 п.2) | `settings put … 1` |

Етап 4 за рішенням замовника = **лише З1**. З2 і З3 лишаються в документі, щоб їх не довелося писати заново.

Чого не робимо: не чіпаємо `uboot`, `trust`, `parameter`, `misc`, `kernel`, `resource`, `recovery`. su не закриваємо (рішення 11). Підпис platform-ключем не використовуємо.

## 2. Факти Android 6.0.1 (AOSP `android-6.0.1_r81`), на яких тримається процедура

| Факт | Джерело в AOSP | Наслідок |
|---|---|---|
| `INSTALL_PACKAGES`, `DELETE_PACKAGES` — `signature\|privileged` | `frameworks/base/core/res/AndroidManifest.xml` | priv-app з **нашим** ключем отримує їх без platform-підпису |
| `grantSignaturePermission`: якщо підпис не збігся, а рівень має `privileged`, дозвіл видається системному застосунку з прапорцем `PRIVILEGED`. Для оновленого (з `/data`) системного застосунку — якщо його копія в `/system` привілейована і запитувала цей дозвіл | `services/.../pm/PackageManagerService.java` | самооновлення агента через OTA (новий APK лягає в `/data/app`) **зберігає** `INSTALL_PACKAGES` |
| Списку `privapp-permissions` в Android 6 немає (він з'явився в Android 8) | — | досить покласти APK у `/system/priv-app` |
| `PackageInstallerSession`: якщо в того, хто встановлює, є `INSTALL_PACKAGES`, то `mPermissionsAccepted = true` і `commit()` ставить пакет без діалогу | `services/.../pm/PackageInstallerSession.java` | тихе встановлення — **публічним** API `PackageInstaller`, прихований `installPackage` не потрібен |
| Downgrade: `INSTALL_ALLOW_DOWNGRADE` перевіряється без умови `ro.debuggable` | `PackageManagerService.installLocationPolicy` | автоматичний відкат агентом можливий. У `SessionParams` поле `installFlags` приховане, його доведеться виставляти рефлексією **[?]** (перевірка — крок 9) |
| `PackageInstallerActivity`: запит від привілейованого застосунку з `EXTRA_NOT_UNKNOWN_SOURCE=true` не вважається «невідомим джерелом» | `packages/apps/PackageInstaller/.../PackageInstallerActivity.java` | після З3 запасний спосіб c від priv-агента лишається робочим, якщо агент передає цей extra |
| Нативні бібліотеки системного застосунку в теці (cluster) **не розпаковуються**, їх шукають у `<тека>/lib/<isa>/`, тобто `lib/arm/` | `PackageManagerService.setNativeLibraryPaths`, `setBundledAppAbi`, `derivePackageAbi` | `libtreadmill_serial.so` агента кладемо в `/system/priv-app/TreadmillUpdater/lib/arm/` |
| Якщо копію в `/system` видалили, а оновлення в `/data` лишилось, пакет стає звичайним, без системних привілеїв | `PackageManagerService` (`no longer present; removing system privileges`) | відкат З1 не ламає встановлений агент: він просто втрачає тихе встановлення |
| `SET_PREFERRED_APPLICATIONS` — лише `signature`. `GRANT_RUNTIME_PERMISSIONS` — `signature\|installer\|verifier`. `INJECT_EVENTS`, `DEVICE_POWER` — `signature` | `AndroidManifest.xml` | priv-app з нашим ключем **не може** сам призначити HOME чи видати runtime-дозволи. Це лишається за провізіонуванням з adb |
| `WRITE_SECURE_SETTINGS` (`signature\|privileged\|development`), `UPDATE_APP_OPS_STATS`, `REBOOT`, `CHANGE_COMPONENT_ENABLED_STATE`, `FORCE_STOP_PACKAGES` — є `privileged` | `AndroidManifest.xml` | priv-агент **міг би** сам вмикати й вимикати «Невідомі джерела» і appops. У цьому етапі не використовуємо: зайві права в маніфест не додаємо |
| `init.rc`: `service flash_recovery /system/bin/install-recovery.sh` — `class main`, `oneshot`, від root. `fs_config`: `install-recovery.sh` має права `0750 root:root` | `system/core/rootdir/init.rc`, `libcutils/fs_config.c` | хук для прав `ttyS3` можна поставити, не чіпаючи `boot` (варіант A) |
| Сервіс без власного SELinux-домену в Android 6 init лише попереджає («needs a SELinux domain defined») і все одно запускає | `system/core/init/init.cpp` | неправильна мітка файлу не зупинить хук. Мітку все одно відновлюємо (`restorecon`) |
| ueventd читає `/ueventd.rc` і `/ueventd.<ro.hardware>.rc` з ramdisk | `system/core/init/ueventd.cpp` | варіант B — правка ramdisk розділу `boot` |
| AOSP su: `system/xbin/su` у `fs_config` — `04750 root:shell`. На R804 права `-rwsr-sr-x root root`, рядки бінарника — AOSP su (`not allowed`, `usage: su [UID[,GID…]] [COMMAND…]`), з uid застосунку `su: not allowed` (П7) | `fs_config.c`; `tablet-run-2026-12-27/report.md`; `stage4-p4-output.md` П4-14 | su пускає лише root і shell (adb). Теза Р12.2 «будь-який застосунок може отримати root» на R804 **не підтверджується**; ризик зменшено в ADR |

### Що дає і чого не дає підпис priv-app нашим ключем (не platform)

- **Дає:** `INSTALL_PACKAGES`, `DELETE_PACKAGES` та інші `signature|privileged`, а також тихе встановлення й видалення будь-якого пакета (зокрема downgrade) публічним `PackageInstaller`. Самооновлення агента через OTA зберігає привілеї.
- **Не дає:**
  - uid `system` (`sharedUserId=android.uid.system` потребує platform-ключа, ADR це відхилив);
  - чисто `signature`-дозволи платформи (`SET_PREFERRED_APPLICATIONS`, `INJECT_EVENTS`, `DEVICE_POWER` тощо);
  - видачу runtime-дозволів;
  - доступ до `/dev/ttyS3`: права DAC від priv-app не змінюються, тому потрібна З2;
  - SELinux-домен `platform_app`. Priv-app з чужим ключем в Android 6 працює як `untrusted_app` **[?]**. При permissive це ні на що не впливає (перевірка: `ps -Z | grep treadmill` після кроку 8).
- **Обмеження:**
  - Оновлення агента в `/data` мусить мати той самий сертифікат, що й копія в `/system`. Перехід на інший ключ (форк) потребує повторного remount.
  - Відкотити агента нижче за versionCode копії в `/system` не вийде: при завантаженні PMS віддає перевагу новішій системній копії.
- **Platform-сертифікат (П3) — не AOSP test-key** (П4-15, 2026-12-27): `Owner` той самий, але SHA-256 інший. Тож підписатися platform-ключем не можемо ні ми, ні сторонні; шлях «системний застосунок з platform-підписом» закритий, лишається priv-app з нашим ключем.

## 3. П4 — перевірки лише для читання (замовник виконує і надсилає вивід)

Команди нічого не змінюють: лише читають властивості, файли й контрольні суми. З Mac/Linux, планшет під'єднано кабелем, доріжка може бути не під'єднана. Вивід можна надіслати цілком. `cmdline` фільтрується, бо в ньому є серійний номер. Повний `getprop` не надсилати.

```sh
# П4-0. Шлях до розділів (далі $BN)
BN=$(adb shell 'ls -d /dev/block/platform/*/by-name' | tr -d '\r'); echo "$BN"
adb shell ls -l "$BN"

# П4-1. Збірка і апаратна платформа (ім'я ueventd.<hw>.rc)
adb shell getprop ro.product.model; adb shell getprop ro.build.version.release
adb shell getprop ro.build.type;    adb shell getprop ro.hardware
adb shell getprop ro.build.fingerprint

# П4-2. dm-verity: чекаємо порожнє veritymode, /system не на dm-*, у fstab без "verify"
adb shell getprop ro.boot.veritymode
adb shell getprop | grep -i verity
adb shell ls -l /dev/block/dm-* 2>&1
adb shell "su 0 cat /proc/mounts" | grep -E ' /system | /data | /cache '
adb shell ls -l /fstab* /verity_key 2>&1
adb shell "su 0 sh -c 'cat /fstab*'" | grep -vE '^#|^$'
adb shell "su 0 cat /proc/cmdline" | tr ' ' '\n' | grep -iE 'verity|selinux|hardware|veritykeyid'

# П4-3. Місце і файлова система /system
adb shell df /system /data

# П4-4. Звідки 0777 на ttyS3: ueventd, init*.rc (і в яких секціях on ...)
adb shell "su 0 sh -c 'ls -l /ueventd*.rc /init*.rc'"
adb shell "su 0 sh -c 'grep -n ttyS /ueventd*.rc /init*.rc'"
adb shell "su 0 sh -c 'grep -n -E \"^on |ttyS\" /init*.rc'"     # у якій секції on … стоїть chmod
adb shell "su 0 sh -c 'grep -rn ttyS /system/etc/*.sh /system/bin/*.sh 2>/dev/null'"
adb shell ls -lZ /dev/ttyS3

# П4-5. Хук варіанта A: чи є flash_recovery і install-recovery.sh
adb shell "su 0 sh -c 'grep -n -A3 flash_recovery /init*.rc'"
adb shell "su 0 ls -lZ /system/bin/install-recovery.sh /system/etc/install-recovery.sh" 2>&1
adb shell "su 0 cat /system/bin/install-recovery.sh" 2>&1 | head -40

# П4-6. Формат розділу boot (ANDROID! чи KRNL) і чи є окремий kernel
adb shell "su 0 dd if=$BN/boot bs=16 count=1 2>/dev/null" | od -A x -t x1z
adb shell "su 0 dd if=$BN/kernel bs=16 count=1 2>/dev/null" | od -A x -t x1z

# П4-7. Розташування розділів (для вирізання з повного образу і для rkdeveloptool)
for n in 5 6 7 11; do echo "p$n: $(adb shell cat /sys/block/mmcblk0/mmcblk0p$n/start /sys/block/mmcblk0/mmcblk0p$n/size | tr -d '\r' | tr '\n' ' ')"; done

# П4-8. Інструменти на пристрої: md5sum/sha1sum (sha256sum на R804 немає), restorecon, log, stat
adb shell "toybox 2>/dev/null | tr ' ' '\n' | grep -xE 'md5sum|sha1sum|sha256sum|stat|chown|cp'"
adb shell ls -l /system/bin/restorecon /system/bin/log /system/bin/toybox /system/bin/toolbox 2>&1

# П4-9. Контрольні суми boot і system, ДВІЧІ: зараз і після перезавантаження.
#       Якщо збігаються — монтування ro не змінює байтів і відкат перевіряємо за md5 (крок 11)
adb shell "su 0 md5sum $BN/boot $BN/system"
#   adb reboot; дочекатися завантаження; повторити рядок вище

# П4-10. Наші пакети: uid, де лежать, прапорці, дозволи
for p in io.github.lakie.treadmill io.github.lakie.treadmill.updater; do
  adb shell dumpsys package $p | grep -E 'userId=|codePath=|versionCode|flags=|OTA_SIGNAL|TREADMILL_ADMIN'
done
adb shell "su 0 grep treadmill /data/system/packages.list"

# П4-11. Нативні бібліотеки в APK агента (на Mac): метод Stored/Deflated
unzip -v treadmill-updater.apk | grep '\.so'

# П4-12. Що зараз у priv-app і SELinux
adb shell ls -lZ /system/priv-app | head -40
adb shell getenforce

# П4-13. Невідомі джерела
adb shell settings get secure install_non_market_apps

# П4-14. su: розмір, права, від кого дозволено
adb shell ls -l /system/xbin/su
adb shell "su 0 strings /system/xbin/su" | grep -iE 'not allowed|usage|uid' | head

# П4-15. П3: чи platform-сертифікат = AOSP test-key (на Mac; відбиток не секрет)
adb pull /system/framework/framework-res.apk /tmp/fw-res.apk
keytool -printcert -jarfile /tmp/fw-res.apk | grep -E 'Owner|SHA256'
#   Порівнювати ЛИШЕ SHA-256 з build/target/product/security/platform.x509.pem AOSP android-6.0.1_r81:
#   openssl x509 -in platform.x509.pem -noout -fingerprint -sha256      # C8:A2:E9:BC:…:19:2A:B8
#   Owner не критерій: на R804 він збігається з AOSP, а відбиток — ні (2D:37:0C:21:…:7D:35:22)

# П4-16. Loader-режим, навчально, лише читання (android-upgrade.md §3.1), потрібне лише для варіанта B:
#   adb reboot loader (або кнопка UPD при подачі живлення) → на Mac. Дозволено ЛИШЕ: ld, rfi, rci, rl, rd.
#   НЕ ВИКОНУВАТИ rcb: на цьому Loader — "Read capability Fail!", після неї rl і rd зависають
#   (вихід лише вимкненням живлення).
#   rkdeveloptool ld        # має бути "Loader" (не "Maskrom")
#   rkdeveloptool rfi       # інформація про flash
#   rkdeveloptool rl 98304 64 boot-head.img        # = бекап skip=106496 count=64 (KRNL): Loader-LBA = Android-LBA − 8192
#   (rl 106496 64 читає Android-LBA 114688 — там нулі; так було 2026-12-27)
#   rkdeveloptool rd        # перезавантаження
```

**Критерії Go для етапу 4** (стан на 2026-12-27 — розділ 0):
1. veritymode порожній, `/system` змонтовано з `/dev/block/...by-name/system` (не `dm-*`), у fstab немає `verify`.
2. `/system` — ext4, вільно ≥ 10 МБ.
3. *(лише для З2)* Відомо, звідки береться `0777`. Якщо `chmod 0777 /dev/ttyS3` стоїть у `on property:sys.boot_completed=1` чи іншій пізній секції, він перекриє хук варіанта A — тоді лише варіант B.
4. md5 `boot` однаковий до й після перезавантаження; `system` — однаковий **без байтів 1024–2047** (суперблок ext4 змінюється при кожному завантаженні). Виконано 2026-12-27.
5. Є `restorecon` і `md5sum`.

Якщо будь-що не так — процедуру доповнюємо, а не імпровізуємо на пристрої.

## 4. Передумови виконання

1. **Окреме рішення замовника** на виконання (дата, хто виконує).
2. П4 зібрано, критерії Go виконано.
3. **Код способу b у реліз-збірці агента** (зараз не реалізовано, `known-debt.md`):
   - `<uses-permission android:name="android.permission.INSTALL_PACKAGES"/>`;
   - тихе встановлення через `PackageInstaller` (сесія → `commit`), коли дозвіл видано;
   - інакше — спосіб c з `EXTRA_NOT_UNKNOWN_SOURCE=true`;
   - виклик `prepareForUpdate()` перед тихим встановленням (Р7.6);
   - downgrade для відкату.
   
   APK взято з релізу, sha256 збігається з `manifest.json`.
4. *(лише для З2, не в етапі 4)* Код консолі й агента вміє працювати з портом `0660 <консоль>:<агент>`. Агент читає порт лише зондом, коли сервіс недоступний (Р7.5): власник — uid консолі, група — uid агента, бо процес застосунку має gid, що дорівнює його uid.
5. **Безпека доріжки:** полотно стоїть, на полотні нікого, **ключ безпеки вийнято** (клавіатура не запустить полотно). Краще від'єднати планшет від доріжки.
6. Стабільне живлення планшета: обрив під час запису `boot` (варіант B) — це вже Loader-режим.
7. На Mac: `adb`, `md5`/`shasum`, `unzip`. Для варіанта B — `rkdeveloptool` і **підтверджена адресація Loader** (розділ 7, рівень 3).

Позначення в командах (Mac):
```sh
BN=/dev/block/platform/ff0f0000.rksdmmc/by-name   # з П4-0
APP=io.github.lakie.treadmill
UPD=io.github.lakie.treadmill.updater
D=/system/priv-app/TreadmillUpdater
B=~/r804-backup-stage4          # тека бекапу цього етапу
```

## 5. Кроки

Кожен крок: дія → перевірка → відкат. Якщо перевірка не пройшла, виконати відкат кроку і зупинитися. Вивід усіх кроків зберігати в `docs/hardware/console-r804/stage4-run-<дата>.md` (без серійних номерів).

### Крок 1. Свіжий бекап

```sh
bash tools/r804-backup/backup.sh "$B"                 # повний mmcblk0 + sha256 (скрипт робить adb root)
adb shell "su 0 md5sum $BN/boot $BN/system $BN/recovery $BN/kernel" | tee "$B/partitions.md5"
# вирізати розділи з повного образу; start/size з П4-7 (сектори по 512): p6 106496/65536, p11 737280/3563520
dd if="$B/r804-mmcblk0.img" of="$B/boot.img"   bs=512 skip=106496 count=65536
dd if="$B/r804-mmcblk0.img" of="$B/system.img" bs=512 skip=737280 count=3563520
md5 -q "$B/boot.img" "$B/system.img"                  # Linux: md5sum; на планшеті sha256sum немає, тому звіряємо md5
shasum -a 256 "$B/boot.img" "$B/system.img" > "$B/partitions.sha256"   # SHA-256 — лише на Mac
# файли, які змінимо (якщо існують)
adb shell "su 0 cat /system/bin/install-recovery.sh" > "$B/install-recovery.sh.orig" 2>&1
adb shell "su 0 sh -c 'cat /ueventd.rc'" > "$B/ueventd.rc"
adb shell settings get secure install_non_market_apps > "$B/unknown-sources.txt"
```
- **Перевірка:** md5 `boot.img` і `system.img` збігаються з `partitions.md5` (еталон П4 до змін: `boot` `557a0056…b8f1`; `system` порівнюємо **без суперблоку** — розділ 0, md5 усього `system` змінюється при кожному завантаженні). Sha256 повного образу записано. Дві офлайн-копії теки `$B`.
- **Відкат:** не потрібен, нічого не змінено.

### Крок 2. Go / No-go
Звірити П4 з критеріями Go (розділ 3), обрати варіант З2 (A або B). Якщо No-go — стоп.

### Крок 3. Прибрати агента з `/data`
Агент, встановлений у `/data`, при сканінгу затіняв би системну копію, а версії могли б розійтися. Детерміновано — видалити його.
```sh
adb uninstall $UPD                       # журнал і налаштування агента зникнуть
```
- **Перевірка:** `adb shell pm list packages | grep updater` — порожньо.
- **Відкат:** `adb install -r treadmill-updater.apk` (попередня збірка зі способом c).

### Крок 4. `/system` → rw
```sh
adb shell "su 0 mount -o remount,rw /system"
```
- **Перевірка:** `adb shell "su 0 cat /proc/mounts" | grep ' /system '` → `rw`. Помилка «read-only» або `dm-verity` → стоп, крок 4-відкат, повернутися до П4.
- **Відкат:** `adb shell "su 0 mount -o remount,ro /system"` або перезавантаження.

### Крок 5. Агент у `/system/priv-app` (З1)
```sh
unzip -j treadmill-updater.apk 'lib/armeabi-v7a/libtreadmill_serial.so' -d lib-arm/
adb push treadmill-updater.apk lib-arm/libtreadmill_serial.so /data/local/tmp/
adb shell "su 0 sh -c '
  mkdir -p $D/lib/arm &&
  cp /data/local/tmp/treadmill-updater.apk $D/TreadmillUpdater.apk &&
  cp /data/local/tmp/libtreadmill_serial.so $D/lib/arm/ &&
  chown -R root:root $D &&
  chmod 0755 $D $D/lib $D/lib/arm &&
  chmod 0644 $D/TreadmillUpdater.apk $D/lib/arm/libtreadmill_serial.so &&
  restorecon -R $D'"
adb shell rm /data/local/tmp/treadmill-updater.apk /data/local/tmp/libtreadmill_serial.so
```
- **Перевірка:**
  - `adb shell "su 0 ls -lZR $D"`: `root root`, `0644`/`0755`, мітка `u:object_r:system_file:s0` **[?]**;
  - `adb shell "su 0 md5sum $D/TreadmillUpdater.apk"` дорівнює `md5 -q treadmill-updater.apk`.
- **Відкат:** `adb shell "su 0 rm -r $D"` (при rw).

### Крок 6. Звуження прав `ttyS3` (З2) — **пропускається**
За рішенням замовника (2026-12-27) порт поки не закриваємо. Варіанти A і B — розділ 6, на майбутнє.

### Крок 7. `/system` → ro
```sh
adb shell "su 0 sync"; adb shell "su 0 mount -o remount,ro /system"
```
- **Перевірка:** `/proc/mounts` → `ro`.
- **Відкат:** не потрібен.

### Крок 8. Перезавантаження і перевірка
```sh
adb reboot; adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done
adb shell pm path $UPD                                     # package:/system/priv-app/TreadmillUpdater/TreadmillUpdater.apk
adb shell dumpsys package $UPD | grep -E 'codePath|flags=|privateFlags|nativeLibrary|primaryCpuAbi|INSTALL_PACKAGES'
#   очікуємо: flags=[ SYSTEM ... ], privateFlags=[ PRIVILEGED ], primaryCpuAbi=armeabi-v7a,
#             android.permission.INSTALL_PACKAGES: granted=true
adb shell dumpsys package $APP | grep OTA_SIGNAL            # granted=true; інакше: adb install -r treadmill-app.apk
adb shell ls -l /dev/ttyS3                                 # без З2 лишається crwxrwxrwx system system
adb logcat -d | grep -E 'treadmill-tty|needs a SELinux domain'
adb shell ps -Z | grep treadmill
```
- *(лише з З2, на майбутнє)* **Перевірка «чужий без root не відкриє»:** відкрити порт лише на читання від uid будь-якого стороннього застосунку (наприклад, Chrome; uid — з `dumpsys package com.android.chrome | grep userId`):
  ```sh
  adb shell "su <uid chrome> sh -c 'exec 3</dev/ttyS3 && echo OPENED || echo DENIED'"   # очікуємо DENIED
  ```
- Консоль: «Налаштування › Діагностика» показує порт «відкрито» (на доріжці — байти йдуть).
- **Відкат:** розділ 7, рівень 1.

### Крок 9. Тихе OTA і відкат агентом
1. Push у dev-гілку → агент ставить нову версію консолі **без діалогу**, коли полотно стоїть (журнал агента). Під час руху — відкладає.
2. Ручний «Відкат» на сторінці агента → попередня версія ставиться без діалогу (перевірка downgrade **[?]**).
3. Самооновлення агента → `pm path $UPD` вказує на `/data/app/...`, `INSTALL_PACKAGES: granted=true` лишається.
- **Відкат:** розділ 7, рівень 1.

### Крок 10. «Невідомі джерела» вимкнути (З3) — **окремим рішенням**, не раніше за крок 9
```sh
adb shell settings put secure install_non_market_apps 0
```
- **Перевірка:** `settings get` → `0`. Наступне OTA проходить тихо.
- **Відкат:** `adb shell settings put secure install_non_market_apps 1`.

### Крок 11. Друге перезавантаження і підсумок
Повторити перевірки кроку 8. Записати md5 `boot` і md5 `system` **без суперблоку** (розділ 0) після змін — це нові еталони. Консоль після перезавантаження може не відкритися сама (вибір домашнього екрана) — це не помилка етапу 4.

**Перевірка відкату** (критерій «готово» 5):
- після рівня 1 (видалення файлів) розділ побайтово **не** повертається до бекапу (звільнені блоки, бітмапи, таблиці inode), тож перевірка — файлами: `ls /system/priv-app` як у П4-12, `pm path $UPD` → `/data/app/…` після повторного встановлення;
- після рівня 2 (`dd` образу): md5 `boot` = еталон; md5 `system` **без суперблоку** = значення з `$B/system.img` (команди розділу 0). Розбіжність лише в байтах 1024–2047 — норма.

## 6. Звуження прав `/dev/ttyS3` — на майбутнє, не в етапі 4

За П4 права `0777` задає лише `/ueventd.rk30board.rc:57`, `install-recovery.sh` немає, `flash_recovery` є — варіант A технічно можливий. Виконувати лише окремим рішенням замовника.

Власник — консоль (`:app`, процес `:link`), група — агент. uid застосунків видає Android при встановленні, тож вони різні на кожному пристрої й змінюються після видалення та повторного встановлення. Тому uid **не вписуємо** в образ, а читаємо при кожному завантаженні з `/data/system/packages.list`.

### 6.1. Варіант A (рекомендовано, коли З2 вирішать робити): хук у `/system`, `boot` не чіпаємо

Механізм: `flash_recovery` з `init.rc` запускає `/system/bin/install-recovery.sh` від root один раз за завантаження, у `class main`. На цей момент `/data` уже змонтовано, а `ueventd` уже створив `ttyS3`, тож потім права більше не скидає: пристрій статичний. Сторонні застосунки стартують пізніше, ніж `system_server` у тому ж класі.

Якщо хук не спрацює (скрипт зламався, пакета немає), права лишаються `0777`, як сьогодні. Завантаження це не ламає, консоль працює.

Вміст `/system/bin/install-recovery.sh` (з бекапу кроку 1 видно, чи був штатний; якщо був — перейменувати його на `install-recovery.sh.orig`, і наш його викличе):
```sh
#!/system/bin/sh
# Treadmil, етап 4: /dev/ttyS3 -> 0660 <uid консолі>:<uid агента>. Запускає init (flash_recovery).
APP=io.github.lakie.treadmill
UPD=io.github.lakie.treadmill.updater
app_uid=; upd_uid=
while read pkg uid rest; do
  [ "$pkg" = "$APP" ] && app_uid=$uid
  [ "$pkg" = "$UPD" ] && upd_uid=$uid
done < /data/system/packages.list
if [ -n "$app_uid" ] && [ -n "$upd_uid" ] && [ -c /dev/ttyS3 ]; then
  chown "$app_uid:$upd_uid" /dev/ttyS3 && chmod 0660 /dev/ttyS3 \
    && log -t treadmill-tty "ttyS3 -> $app_uid:$upd_uid 0660" \
    || log -t treadmill-tty "chown/chmod failed"
else
  log -t treadmill-tty "packages not found; ttyS3 unchanged"
fi
[ -x /system/bin/install-recovery.sh.orig ] && exec /system/bin/install-recovery.sh.orig
exit 0
```
Встановлення (у кроці 6, `/system` у rw):
```sh
adb push install-recovery.sh /data/local/tmp/
adb shell "su 0 sh -c '
  [ -f /system/bin/install-recovery.sh ] && mv /system/bin/install-recovery.sh /system/bin/install-recovery.sh.orig
  cp /data/local/tmp/install-recovery.sh /system/bin/install-recovery.sh &&
  chown root:root /system/bin/install-recovery.sh && chmod 0750 /system/bin/install-recovery.sh &&
  restorecon /system/bin/install-recovery.sh'"
```
- **Перевірка:**
  - `ls -lZ /system/bin/install-recovery.sh` → `-rwxr-x--- root root u:object_r:install_recovery_exec:s0` **[?]** (мітку дає `file_contexts` збірки);
  - після перезавантаження: `logcat -d | grep treadmill-tty` і `ls -l /dev/ttyS3`.
- **Відкат:** при rw `rm /system/bin/install-recovery.sh`, повернути `.orig` (якщо був) → `chmod 0777 /dev/ttyS3` одразу або перезавантаження.
- **Обмеження:**
  - Після видалення й повторного встановлення консолі чи агента (новий uid) порт відкриється новому uid лише після перезавантаження. Звичайне OTA (`install -r`) uid не змінює.
  - Якщо `chmod 0777` стоїть у пізній секції `init*.rc` (П4-4), хук програє — тоді варіант B.

### 6.2. Варіант B: ramdisk розділу `boot` (ueventd + той самий хук)

Коли потрібен: П4-4 показав пізній `chmod 0777`, або треба закрити порт уже з моменту створення пристрою (fail-closed). У ramdisk змінюємо рядок `/dev/ttyS3 …` у `ueventd.<ro.hardware>.rc` (або прибираємо пізній `chmod 0777` з `init.<hw>.rc`) на `0660 system system`. Відкриття для наших uid усе одно робить хук 6.1: лише він знає uid.

Особливість: якщо хук не спрацює, порт закритий для всіх. Консоль не працює, але доріжка працює від кнопок. Це безпечний бік.

Передумова: **підтверджений рівень 3 відкату** (адресація Loader з'ясована, розділ 7). Зламаний ramdisk може не дати піднятися навіть `adbd`, і тоді лишається лише Loader. **Без підтвердженого рівня 3 варіант B не виконується.**

1. **Формат** (П4-6, 2026-12-27): **`KRNL`** — ramdisk у контейнері Rockchip: `4b52 4e4c` («KRNL»), довжина `6c bc 1b 00` = 0x001bbc6c = 1 817 708 байтів (LE), далі gzip (`1f 8b`), за ним 4 байти CRC Rockchip. Ядро — окремо в `kernel` (p5, теж `KRNL`), його не чіпаємо. Інструменти AOSP (`unpackbootimg`, `abootimg`, `mkbootimg`) **не підходять**.
2. **Розпакувати копію `$B/boot.img`** (на Linux):
     ```sh
     len=$(od -A n -t u4 -j 4 -N 4 boot.img | tr -d ' ')
     tail -c +9 boot.img | head -c "$len" > ramdisk.cpio.gz
     mkdir r && (cd r && gunzip -c ../ramdisk.cpio.gz | cpio -idm)
     ```
3. **Правка:** лише рядок `ttyS3` в `r/ueventd.<hw>.rc` (або `chmod` в `r/init.<hw>.rc`). `diff -r` проти розпакованого оригіналу — одна зміна.
4. **Запакувати:** `(cd r && find . | sort | cpio -o -H newc -R 0:0 | gzip -9) > new.cpio.gz`. Права файлів зберігаються з розпакування; власник — root.
   - `rkcrc -k new.cpio.gz boot-new.img` (з `rkflashtool`, open source) — додає заголовок `KRNL`, довжину і CRC;
   - контроль інструмента до будь-якого запису: `rkcrc -k ramdisk.cpio.gz same.img` з **незміненого** ramdisk має дати файл, байт-у-байт рівний першим `len+12` байтам `boot.img` (`cmp`). Не збігається — інструмент не той, стоп;
   - розмір `boot-new.img` ≤ 32 МБ (розділ p6, 65536 секторів).
5. **Контроль без запису:** розпакувати `boot-new.img` тим самим способом → `diff -r` з `r/` порожній.
6. **Запис** (полотно стоїть, живлення стабільне):
   ```sh
   adb push boot-new.img /data/local/tmp/
   adb shell "su 0 dd if=/data/local/tmp/boot-new.img of=$BN/boot bs=1048576 && su 0 sync"
   adb shell "su 0 dd if=$BN/boot bs=1048576 count=<МБ boot-new> 2>/dev/null | md5sum"   # = md5 boot-new.img, доповнений до МБ
   ```
- **Перевірка:** перезавантаження → `ls -l /dev/ttyS3` → `crw-rw---- u0_a… u0_a…` (з хуком) і `grep ttyS3 /ueventd*.rc`.
- **Відкат:**
  - система завантажується → `adb push "$B/boot.img"` і `dd` назад в `$BN/boot`, `sync`, перезавантаження;
  - не завантажується → Loader-режим, розділ 7, рівень 3.

## 7. Повний відкат

| Рівень | Коли | Як |
|---|---|---|
| **1. Файли через adb** | Android завантажується | `remount,rw` → `rm -r /system/priv-app/TreadmillUpdater` → (лише якщо робили З2) видалити наш `install-recovery.sh` (штатного на R804 немає) → `sync`, `remount,ro` → (лише якщо робили З3) `settings put secure install_non_market_apps <значення з $B>` → перезавантаження → `adb install -r treadmill-updater.apk` (збірка зі способом c). Якщо агент встигнув оновитися через OTA, його копія в `/data` лишиться звичайним застосунком без привілеїв (AOSP PMS). Тоді `adb uninstall $UPD` і встановити заново |
| **2. Розділи з образу через adb** | Android завантажується, але стан `/system` чи `boot` невідомий | `boot`: `adb push "$B/boot.img" /data/local/tmp/` → `su 0 dd of=$BN/boot` → `sync`. `system` (1,7 ГБ): потрібне місце в `/data` (П4-3). `/system` змонтований ro: `su 0 dd if=/data/local/tmp/system.img of=$BN/system bs=1048576 && sync && reboot`. Після завантаження: md5 `boot` = еталон, md5 `system` **без суперблоку** = з кроку 1 (розділ 0). Якщо місця немає — рівень 3, але запис через Loader **не підтверджений** |
| **3. Loader / MaskROM** — адресацію підтверджено **лише для читання** | не завантажується або не піднімається adb | `adb reboot loader` (якщо adb живий) або кнопка `UPD` при подачі живлення → `rkdeveloptool ld` (`Loader`). Читання: `rl <LBA_android − 8192> <к-сть> файл` (`boot` — 98304, `system` — 729088). **ЗАБОРОНЕНО `wl`**, доки запис не перевірено: зокрема `wl 106496 …`, `wl 737280 …` (за зсувом читання вони лягли б на 4 МБ далі, всередину того ж розділу) і `wl 0 r804-mmcblk0.img` (весь образ зсунувся б на 4 МБ; перші 8192 сектори з такою адресацією, ймовірно, недоступні). Кандидати після перевірки запису: `boot` → `wl 98304`, `system` → `wl 729088`. **Не виконувати `rcb`** (зависання обміну). Без лоадера на eMMC плата сама падає в MaskROM: `rkdeveloptool db rk3368_loader.bin` (з `rkbin`, `boot_merger RKBOOT/RK3368MINIALL.ini`); адресацію там треба перевіряти так само. Аналоги: `upgrade_tool`, RKDevTool — їхню адресацію теж не перевірено. Подробиці — `android-upgrade.md` §3.1 |

Рівень 3 — єдиний, що працює без Android, і запис через нього **не підтверджений**. Поки так, будь-яка зміна, після якої Android може не завантажитися (варіант B, будь-який запис у `boot`, `kernel`, `uboot`, `trust`, `parameter`, `misc`), **не виконується**. З1 (лише файли в `/system`) допустима: при збої `adbd` піднімається раніше за `system_server`, і відкат іде рівнями 1–2.

**Адресація читання — підтверджено 2026-12-27** (`stage4-p4-output.md`, «Адресація Loader»): у двох точках (`boot`, `system`) `rl` за `LBA_android − 8192` збігся з бекапом (у `system` — крім суперблоку, який змінюється при кожному завантаженні).

**Як безпечно перевірити запис, якщо колись знадобиться** (лише опис; виконання — окремим рішенням замовника):
1. Мішень — розділ, якого не шкода і який не змонтований: `kpanic` (p10). Якщо він менший за ~8,1 МБ (16448 секторів), — `cache` (p9) з подальшим очищенням `cache` у recovery. Межі: `adb shell cat /sys/block/mmcblk0/mmcblk0p10/start /sys/block/mmcblk0/mmcblk0p10/size`.
2. Обрати Android-LBA `A` усередині мішені так, щоб `A − 8192` і `A + 8192` (з запасом 64 сектори) теж лежали в ній: тоді за будь-якої з трьох гіпотез (зсув −8192, без зсуву, +8192) запис не вийде за межі мішені.
3. В Android зберегти три ділянки по 64 сектори: `A − 8192`, `A`, `A + 8192` (`su 0 dd if=/dev/block/mmcblk0 bs=512 skip=<…> count=64`), md5 кожної.
4. Підготувати на Mac `pattern.img` — 64 сектори з розпізнаваним вмістом (наприклад, повторений рядок `TREADMIL-WL-TEST` і номер спроби), щоб не сплутати з наявними даними.
5. Loader: `rl (A − 8192) 64 before.img` = ділянка `A` з кроку 3 (ще раз підтвердити читання) → `wl (A − 8192) pattern.img` → `rl (A − 8192) 64 after.img` = `pattern.img` → `rd`. `rcb` не виконувати.
6. Android: ділянка `A` = `pattern.img`, а `A − 8192` і `A + 8192` — без змін (md5 з кроку 3). Лише тоді зсув запису = зсуву читання.
7. Повернути вміст: `su 0 dd if=<збережена ділянка A> of=/dev/block/mmcblk0 bs=512 seek=A count=64`, звірити md5.
8. Будь-який інший результат — запис через Loader не використовувати; відкат лише рівнями 1–2.

Повний образ через Loader (`wl 0 …`) не виконувати навіть після цієї перевірки: перші 8192 сектори (IDB-лоадер) з адресацією Loader недоступні, і це окреме рішення з окремою процедурою (MaskROM).

## 8. Критерії «готово» (етап 4, Р11)

1. Після **двох** перезавантажень: агент — `SYSTEM` + `PRIVILEGED`, `INSTALL_PACKAGES: granted=true`, бібліотека знаходиться (зонд порту працює).
2. OTA консолі ставиться тихо, без діалогу і без su, лише при `IDLE`. Під час руху відкладається (гейт Р7.4 не змінився).
3. Відкат агентом (downgrade) працює без діалогу. Самооновлення агента зберігає привілеї.
4. Права `ttyS3` не змінились (`crwxrwxrwx system system`), консоль відкриває порт як раніше.
5. Відкат перевірено: рівень 1 виконано і повторно застосовано на пристрої (перевірка файлами), або після рівня 2 md5 `boot` = еталон і md5 `system` без суперблоку = з кроку 1 (крок 11). Рівень 3 для З1 не обов'язковий, але в звіті зазначити, що запис через Loader не підтверджений.
6. *(на майбутнє, З2/З3)* `ttyS3` → `0660 <консоль>:<агент>`, сторонній uid — `DENIED`; `install_non_market_apps = 0` і запасний спосіб c працює; для варіанта B — навчальне читання рівня 3.
7. Звіт `stage4-run-<дата>.md` з виводом усіх перевірок, без серійних номерів.

## 9. Ризики

| Ризик | Ймовірність / вплив | Пом'якшення |
|---|---|---|
| Bootloop після правки ramdisk (варіант B, на майбутнє) | середня / високий | Варіант A за замовчуванням. B — лише після **підтвердженого рівня 3** (адресація Loader), з бекапом `boot` і перевіркою `diff -r` перепакованого образу |
| Відкат через Loader пише не туди | читання: зсув −8192 підтверджено; запис — невідомо / критичний | `wl` заборонено (розділ 7); перевірка запису — лише за описом розділу 7, окремим рішенням |
| Зависання Loader після `rcb` | підтверджено 2026-12-27 / середній | `rcb` не використовувати; вихід — вимкнення живлення |
| Bootloop після змін `/system` (варіант A) | низька / середній: adb піднімається раніше за `system_server` | рівень 1 через adb. Хук закінчується `exit 0`, помилка в ньому завантаження не зупиняє |
| dm-verity увімкнено, а `/system` змінено | за П4 verity немає / — | повторити П4-2 перед виконанням |
| Агент не отримав `INSTALL_PACKAGES` (не та тека, `/data`-копія затінила, немає `uses-permission`) | середня / низький | крок 3, перевірка кроку 8. Спосіб c лишається |
| Бібліотека агента не знайдена (`UnsatisfiedLinkError`) | середня / низький | `lib/arm/` поруч з APK (розділ 2). Перевірка `nativeLibraryDir` |
| Новий uid після перевстановлення → порт закритий до перезавантаження | висока при перевстановленні / низький | у провізіонуванні — перезавантаження після встановлення. Діагностика порту на екрані «Оновлення» (`known-debt.md`) |
| Пізній `chmod 0777` перекриває хук (З2) | за П4 — немає (лише `ueventd.rk30board.rc:57`) / — | — |
| Зміна ключа підпису (форк) | — / середній | системну копію агента замінити повторним remount, інакше `INSTALL_FAILED_UPDATE_INCOMPATIBLE` |
| Platform-ключ (П3) | за П4 — не AOSP test-key / — | системного підпису немає ні в нас, ні в сторонніх; працюємо як priv-app з нашим ключем |
| Обрив живлення під час `dd` у `boot` | низька / високий | стабільне живлення; рівень 3 |
| Сторонній застосунок пише в `ttyS3` (порт лишається `0777` за рішенням замовника) | низька / високий | su пускає лише root і shell (П4-14, П7), тож root застосунки не отримують; лишається доступ без root через `0777`. Р12.2: детектор чужого власника порту, З2 — коли замовник вирішить |

## 10. Відкриті питання

- ~~Формат `boot`~~ — `KRNL` (П4-6, закрито).
- Мітки SELinux після `restorecon` (`system_file` для priv-app; `install_recovery_exec` — лише для З2) — крок 5.
- ~~Чи змінює завантаження байти `system`~~ — так, лише суперблок (байти 1024–2047); порівнюємо без нього (П4-9, закрито).
- ~~Адресація `rkdeveloptool` для читання~~ — `LBA_loader = LBA_android − 8192`, підтверджено в двох точках (закрито 2026-12-27).
- **Адресація `wl` (запис) у Loader** — не перевірено; спосіб перевірки — розділ 7. Відкрито, блокує рівень 3 і варіант B.
- Консоль як HOME після перезавантаження — передано в код; у провізіонуванні вибрати «Завжди».
- Downgrade через `PackageInstaller` з прихованим `installFlags` — крок 9.
- Домен SELinux priv-app з нашим ключем — крок 8 (`ps -Z`).
