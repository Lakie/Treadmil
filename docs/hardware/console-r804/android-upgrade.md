# Оновлення Android на консолі R804: дослідження здійсненності (2026-12-27)

Автор: Залізний Бородач. Статус: **дослідження**. На пристрої нічого не робилось і не прошивалось.
Рішення в ADR: `docs/adr/0001-console-app-architecture.md`, розділ **Р14**.

Позначка **[?]** означає, що факт не перевірено на нашому залізі.

## 0. Коротко

- **Оновлювати Android заради застосунку не потрібно.** Застосунок (minSdk 23) працює на 6.0.1.
  Оновлення потрібне лише для **сучасного браузера**, тобто для YouTube Premium.
- **Android 7.1, 8.1 і 9 браузерну проблему не вирішують:**
  - Chrome для 7.x закінчився на версії 119 (листопад 2023);
  - для 8.x і 9 — на версії 138 (серпень 2025).
  Сенс має **лише Android 10 і новіші** (Chrome 139+ потребує Android 10).
- **Для RK3368 реально доступний лише один Android 10: прошивка автомагнітол PX5** (Rockchip/MTC, ядро 4.19, драйвер GPU PowerVR G6110).
  - Є робочий публічний прецедент: POS-термінал Citaq H10-3 на RK3368 переведено на Android 10 з GPU, тачем, Wi-Fi і Google Play.
  - Завантажувач і розмітку там не змінювали, сток лишився на eMMC як запасний.
- **Факт для Р13:** останній Chrome для Android 6 — **106** (вересень 2022), а не ≈119, як записано в ADR. Сучасного браузера, що підтримує API 23, у грудні 2026 немає (деталі в §2.3).
- ~~Рекомендація (перша редакція): порт «а» після v1, «г1» як альтернатива.~~ **Переглянуто після відповідей замовника (раунд 6), див. §7:**
  - горизонт — «роки», а Android 10 з PX5 дає Chrome, ймовірно, лише на 1–2 роки, без оновлень безпеки. Тому **порт «а» не рекомендуємо**;
  - **рекомендовано «г1»: новий пристрій з Android 14+, R804 лишається недоторканим як запасний варіант**;
  - шлях «в» (Firefox 143 / Chrome 106) — лише як тимчасовий місток до нового заліза.

## 1. Що знайдено (джерела в кінці)

| Що | Стан | Значення для нас |
|---|---|---|
| **Citaq H10-3 → Android 10** (`Crux4000/citaq-h10-android10`) | Працює на 4 терміналах. Ядро PX5 4.19.111, GLES 3.1 на G6110, WebView 157, Play, sign-in. Стоковий U-Boot `2017.02-RK3368`, без зміни розмітки. Android 10 запускають спершу зі слота recovery | Найближчий прецедент: той самий SoC, userdebug, adb root. Дає перелік граблів (хеш образу Rockchip, cmdline через DTB, «вирізання» автомобільного MCU, PMIC, тач, Wi-Fi) |
| Прошивка PX5 Android 10 (`CHS7_PX5_10.0_IMG(20200603)`, 1.06 ГБ, `super.img` 2.37 ГБ) | Пропрієтарна, з бібліотеки Hal9k. Не з офіційного джерела | **Поширювати в нашому публічному репозиторії не можна.** Кожен власник завантажує сам. Ліцензійно сіра зона |
| Rockchip kernel на GitHub (`rockchip-linux/kernel`) | DTS для RK3368 є в `develop-4.4`, `develop-4.19`, `develop-5.10`: `rk3368-px5-evb`, `rk3368-tablet`, `rk3368a-817-tablet`, `rk3368-sheep-lvds`, `rk3368-geekbox`, `rk3368-r88`, `rk3368-lion` та інші | Ядро і DTB можна зібрати самим (GPL). Вузли LVDS, eDP і DSI у `rk3368.dtsi` є |
| Rockchip u-boot (`next-dev`) | `rk3368-evb`, `-px5-evb`, `-geekbox`, `-sheep`, `-lion` | Open-source U-Boot для RK3368 існує, але міняти завантажувач **не плануємо** |
| `rkbin` | `RKBOOT/RK3368MINIALL.ini`, `rk3368_ddr_600MHz_v2.06.bin`, `rk3368_usbplug_v2.68.bin`, `rk3368_miniloader_v2.68.bin` | Можна зібрати лоадер для maskrom: `boot_merger RK3368MINIALL.ini` → `rkdeveloptool db` |
| `rkdeveloptool` (open source) / RKDevTool, `upgrade_tool` (Rockchip, закриті) | Підтримують rockusb/maskrom | Шлях відновлення з повного образу (§3.1) |
| Офіційний Android 7.1/8.1/9/10 BSP Rockchip для RK3368 | Публічно **не знайдено**. Є лише старі SDK 5.1 (GeekBox, Tronsmart Orion R68, ядро 3.10). Свіжі SDK Rockchip дає під NDA | Шлях **б** без SDK — це AOSP з нуля плюс блоби GPU з PX5 |
| LineageOS / AOSP для RK3368 | Офіційних і живих неофіційних збірок **не знайдено**. Автор порту Citaq: LineageOS потребує тих самих блобів PX5, тобто дійде максимум до 17.1 (= Android 10) | Нічого не дає понад шлях **а** |
| Mainline Linux на RK3368 | Завантажується, але Mesa не підтримує G6110, тож рендеринг програмний | Не для Android-консолі з відео |
| «R804 Lepow» | Публічних згадок, схем і прошивок **не знайдено**. Hammer розповсюджує лише APK Kinomap через USB | Усе про плату беремо з нашого бекапу і з adb |

## 2. Шляхи

### 2.1. Порівняння

| Шлях | Що дає | Трудомісткість, людино-тижні | Ризик | Оцінка |
|---|---|---|---|---|
| **а. Порт PX5 Android 10** (за методикою Citaq) | Android 10, актуальний Chrome і WebView, поки Chromium підтримує API 29 **[?]**. Новіший CA-store, `network_security_config`, multi-display API | **6–12** (оптимістично 4, якщо U-Boot приймає образ, а тач і Wi-Fi є в ядрі PX5). Плюс ~0.5 на квартал на супровід | **середній–високий**: прогалини в драйверах; ризик «цеглини» низький, якщо сток лишається (§3) | **можливо після v1**, якщо пройдуть §4 і §3.1 |
| **б. Збірка з BSP** (Android 9/10 + наш device tree) | Те саме, що **а**, але чисте й відтворюване | **16–30+**. SDK під NDA; блоби G6110 все одно з PX5 | високий | **не рекомендовано** |
| **в. Лише браузер на Android 6** | YouTube у браузері без зміни ОС | **0.2–0.5** (перевірка) | низький для заліза, високий для безпеки акаунта (браузер без оновлень) | **зробити зараз**, але горизонт — місяці, не роки |
| **г1. Замінити Android-плату** на сучасну SBC (RK3566/RK3568/RK3588S з Android 11–14) на тій самій панелі, лінк — USB-UART 5 V TTL до `TX3/RX3` | Новий Android з оновлюваним Chrome на роки. Повна зворотність: стара плата лежить у шухляді | **3–6** (підбір плати під інтерфейс панелі та тачу, живлення від `DC_IN` 9.7 В, механіка). Залізо ~60–150 USD **[?]** | низький–середній | **порахувати як альтернативу а** |
| **г2. Окремий пристрій** (сучасний планшет на кронштейні) для YouTube | YouTube Premium нативно | ~0 розробки | низький | запасний варіант без розробки |
| г3. SmartTube / ReVanced-клієнти | Відео без реклами | — | порушують умови YouTube | **відхилено** (як у Р13) |

### 2.2. Шлях а — що саме треба адаптувати під R804

1. **Завантажувач.** У Citaq U-Boot `2017.02-RK3368-06` перевіряє SHA-1 образу за рецептом Rockchip і бере DTB із секції «second» образу.
   - Який U-Boot у нас (legacy 2014.10 чи next-dev 2017.x) — **[?]**. Це перший фільтр «так/ні»; рядок версії можна взяти з бекапу (§4.1).
2. **DTB під R804.** Береться з нашого `resource` (p4) і переноситься на PX5: панель, тач, Wi-Fi/BT, аудіокодек, PMIC, GPIO підсвітки, **UART3 (`serial@ff1b0000`, alias `serial3` → `ttyS3`)**.
   - Номер UART задаємо самі, тому `ttyS3` можна зберегти.
3. **Панель 1920×1080 ~15″** — найімовірніше, dual-LVDS або eDP **[?]**.
   - Ядро PX5 ігнорує `rockchip,data-mapping`, читає `bus-format`, а неправильний формат дає хибні кольори (досвід Citaq).
   - Таймінги беремо з нашого DTB.
4. **Тач** — контролер **[?]**. У ядрі PX5 є Goodix. Інший контролер означає драйвер у userspace (I²C → uinput, як `ilits` у Citaq) або модуль ядра з точними CRC.
5. **Wi-Fi/BT** — модуль **[?]**. Для AP62xx (Broadcom) є рецепт Citaq: `bcmdhd.ko`, зібраний під ядро PX5. Для Realtek — окремий модуль.
6. **Автомобільний фреймворк MTC.** Патчі `CarService` у `services.jar`, приховування odex, стаб `thermalservice`, серійний номер для Play.
   - Можна взяти з Citaq, якщо прошивка та сама.
   - **Важливо:** з'ясувати, який UART фреймворк MTC/GPS відкриває для «MCU автомобіля». Він не має зачіпати наш `ttyS3` **[?]**.
7. **Розмітка.** `super.img` 2.37 ГБ не вміщається в `system` (1.7 ГБ). Як у Citaq: `super` + `metadata` + `cache` + `userdata` кладемо всередину нашого `userdata` (p15, 5.2 ГБ).
   - Лишається ~2.5 ГБ даних. `/data` стоку при цьому **стирається** (корисного там немає, рішення 13).
8. **Debug UART обов'язковий** з першого дня: площадки `RX GND` біля micro-USB (гіпотеза з `recon.md`), адаптер USB-UART 3.3 В, 115200 **[?]**.

### 2.3. Шлях в — браузер на Android 6 (стан на 2026-12)

| Браузер | Остання версія для API 23 | Оновлюється? | Вхід у Google / YouTube Premium |
|---|---|---|---|
| Chrome | **106** (M106 — остання для Android 6; M107+ потребує Android 7) | ні, з 2022 | Google може показати «браузер не підтримується» для старих версій ([support 7675428](https://support.google.com/accounts/answer/7675428)) **[?]** |
| Android System WebView | ті самі ~106 (WebView іде за мінімумом Chromium) **[?]** | ні | вхід у WebView блокується в будь-якому разі (`disallowed_useragent`) |
| Firefox | **143** (вересень 2025). З Firefox 144 мінімум Android 8. ESR для Android немає | ні, з жовтня 2025 | Firefox — підтримуваний Google браузер. Вхід і Premium на `m.youtube.com` мають працювати **[?]**. Рушій новіший за Chrome 106 на 3 роки |
| Kiwi | архівовано у січні 2025; останні збірки потребують Android 7+ | ні | — |
| Cromite / Bromite | Cromite — Android 10+; Bromite закинуто у 2022 | — | — |

**Висновок по в:**
- Сучасного й оновлюваного браузера для API 23 немає.
- Найкраще, що є, — **Firefox 143** (APK `armeabi-v7a` з `archive.mozilla.org`) або наявний Chrome.
- Це працює «поки YouTube і Google не відріжуть старий рушій», без оновлень безпеки. Для акаунта це гірше, ніж Chrome на Android 10.
- Перевірка коштує годину: встановити Firefox 143, увійти **окремим «телевізійним» акаунтом**, відкрити 3–5 відео, перевірити рекламу, підписки й історію.
- **Пропоную додати це в С2-2 поруч із Chrome.**

## 3. Ризики

### 3.1. Цеглина і відновлення

- **Maskrom гарантує відновлення.** Він у ROM SoC, стерти його неможливо, а з eMMC без валідного лоадера RK3368 сам падає в rockusb/maskrom по OTG.
  - Умови: справний micro-USB OTG і живлення.
  - Лишається ризик апаратних пошкоджень (наприклад, закорочування не тих контактів).
- **Як відновлювати:**
  1. **Loader-режим** (U-Boot живий, зламано ядро чи система): кнопка **`UPD`** на платі при подачі живлення.
     - Найімовірніше, це «recovery key» Rockchip, тобто loader rockusb, а не maskrom **[?]**.
     - Потім `rkdeveloptool ld` (має показати `Loader`) → `rkdeveloptool wl 0 r804-mmcblk0.img` → `rkdeveloptool rd`.
     - На Windows те саме робить RKDevTool (Download Image / «Write by address» з 0x0).
  2. **Maskrom** (зламано лоадер). Плата сама потрапляє в maskrom, коли лоадера на eMMC немає. Якщо лоадер напівживий:
     - примусово — закоротити CLK або D0 eMMC на GND під час увімкнення (точки на R804 невідомі **[?]**, потрібне фото плати з обох боків);
     - далі `rkdeveloptool db rk3368_loader.bin` (з `rkbin`: `boot_merger RKBOOT/RK3368MINIALL.ini`) → `wl 0 r804-mmcblk0.img` → `rd`.
- **Наш бекап** — сирий образ усього `mmcblk0` (7 818 182 656 байт, SHA-256 `cdef3511…276e`). Він містить IDB-лоадер (сектор 64), `parameter`, `uboot`, `trust` і всі розділи.
  - `boot0/boot1/RPMB` в образ не входять; Rockchip legacy їх зазвичай не використовує **[?]**.
  - **До будь-якого запису** треба офлайн переконатися, що IDB на місці (§4.1).
- **Обов'язкова передумова шляху а — «навчальне відновлення»:**
  1. увійти в loader-режим кнопкою `UPD`;
  2. `rkdeveloptool ld`, потім `rkdeveloptool rfi` (лише читання);
  3. прочитати перші 64 МБ (`rkdeveloptool rl 0 131072 head.img`) і звірити з бекапом.
  Нічого не пишемо. Не пройшло — порт не починаємо.
- **За методикою Citaq сток не чіпаємо:**
  - нічого не пишемо в `uboot`, `trust`, `parameter`, `misc`;
  - Android 10 спершу живе в слоті `recovery`;
  - відкат — записати назад `boot`.

### 3.2. Інші ризики

| Ризик | Ймовірність / вплив | Пом'якшення |
|---|---|---|
| Немає драйвера тачу / Wi-Fi / панелі в ядрі PX5 | середня / високий (робота стоїть) | Зібрати дані §4 до рішення. Userspace-драйвер тачу. `bcmdhd` під ядро PX5. Таймінги панелі з нашого DTB |
| U-Boot R804 не приймає чужий образ (інший рецепт хешу, legacy 2014.10) | невідомо / блокує шлях а | Перевірити версію офлайн з бекапу. Міняти завантажувач — лише з окремою процедурою, бо це вже ризик для maskrom-ланцюжка |
| Зміна номера UART / фреймворк MTC тримає наш порт | низька / високий | Alias `serial3` задаємо в нашому DTB. Перевірити, які tty відкривають сервіси MTC/GPS. Перевірка сумісності `:app` (кадри `A5 … XOR`) лишається |
| SELinux enforcing на Android 10 → `untrusted_app` не відкриє `/dev/ttyS3` | висока / високий | DTB керує cmdline (`androidboot.selinux=permissive`) або правило sepolicy + `ueventd` 0666 |
| Google: пристрій не сертифіковано (Play Protect) → GMS-вхід блокується | середня / середній | Для Chrome-входу на сайт GMS не потрібна. Для Play — реєстрація GSF ID на `google.com/android/uncertified`. У Citaq Play і sign-in запрацювали після стабу та виправлення серійного номера |
| Прошивка PX5 без оновлень безпеки (патч 2020, Android 10 EOL) | висока / середній | Безпечніше, ніж Android 6 з Chrome 106, але не «сучасно». Окремий акаунт для доріжки |
| Ліцензія: прошивку PX5 не можна класти в публічний репозиторій | висока / середній для Р12.1 | Скрипти й патчі — у репозиторії, образ кожен качає сам. Або порт лише для консолі замовника |
| Тепло (без радіатора Citaq зависав від хибного датчика) | низька (на R804 є радіатор) | Перевірити `tsadc`/`xin32k` у DTB, ліміт CPU |
| Скінчиться підтримка Android 10 у Chromium | невідомо, ймовірно 2027–2028 **[?]** | Горизонт шляху а — 1–2 роки. Шлях г1 дає довший |

## 4. Що зняти для оцінки (лише читання)

### 4.1. Офлайн, з бекапу на Mac (пристрій не потрібен, пріоритет)
Образ `~/r804-backup/r804-mmcblk0.img`. Команди лише читають образ:
```sh
IMG=~/r804-backup/r804-mmcblk0.img
# таблиця розділів Rockchip (parameter) — зазвичай з сектора 0x2000, рядок CMDLINE/mtdparts
dd if="$IMG" bs=512 skip=8192 count=8 2>/dev/null | strings | head -40
# IDB-лоадер на секторі 64 має бути не нульовим (інакше бекап не відновить лоадер)
dd if="$IMG" bs=512 skip=64 count=4 2>/dev/null | xxd | head -8
# версія U-Boot і лоадера
strings -n 10 "$IMG" | grep -m 10 -E "U-Boot 20[0-9]{2}|miniloader|DDR Version|Rockchip UBOOT"
```
Далі за зміщеннями з `mtdparts` вирізати `resource` (p4), розпакувати `rk-kernel.dtb` (`resource_tool --unpack` з `rockchip-linux/u-boot/scripts`) і `dtc -I dtb -O dts`.
З DTS видно:
- панель (`lvds`/`edp`/`dsi`, `display-timings`, `bus-format`);
- тач (вузол `touchscreen@..` на I²C);
- Wi-Fi (`wireless-wlan`, `wifi_chip_type`);
- кодек;
- PMIC (`rk808`/`rk818`/`act8846`);
- UART-и та aliases.

### 4.2. З планшета через adb (лише читання; вивід перенаправляється на Mac, не на пристрій)
```sh
adb root
# ОС, ядро, SoC, пам'ять
adb shell getprop                               > r804-getprop.txt
adb shell cat /proc/version
adb shell cat /proc/cpuinfo
adb shell cat /proc/cmdline                      # містить серійний номер — не публікувати
adb shell cat /proc/meminfo | head -3
adb shell cat /proc/partitions
adb shell ls -l /dev/block/platform/*/by-name/
adb exec-out cat /proc/config.gz                 > r804-kconfig.gz   # якщо є
# модулі, вендорні файли, прошивки
adb shell cat /proc/modules
adb shell ls -lR /system/lib/modules /vendor/lib/modules
adb shell ls -l /vendor /system/vendor /system/etc/firmware /vendor/firmware /system/vendor/firmware
adb shell ls -l /system/lib/hw /vendor/lib/hw
# живий device tree
adb shell cat /proc/device-tree/compatible /proc/device-tree/model
adb shell ls /proc/device-tree /proc/device-tree/aliases
adb shell ls /sys/firmware/                      # чи є fdt (на 3.10 може не бути)
# журнали ядра (кільцевий буфер міг перезаписатися — краще одразу після перезавантаження)
adb shell dmesg                                  > r804-dmesg.txt
adb shell cat /proc/last_kmsg                    > r804-last_kmsg.txt
# панель і дисплей
adb shell ls /sys/class/display /sys/class/graphics /sys/class/backlight
adb shell cat /sys/class/graphics/fb0/modes /sys/class/graphics/fb0/virtual_size
adb shell dumpsys SurfaceFlinger | head -60      # GLES/GPU, роздільна здатність
adb shell "ls /proc/device-tree | grep -i -E 'lvds|edp|dsi|panel|backlight|vop'"
# тач та інші I2C
adb shell cat /proc/bus/input/devices
adb shell getevent -lp
adb shell "for d in /sys/bus/i2c/devices/*; do echo \$d \$(cat \$d/name 2>/dev/null); done"
# Wi-Fi / BT
adb shell "getprop | grep -i -E 'wifi|wlan|bt|bluetooth'"
adb shell "for d in /sys/bus/sdio/devices/*; do echo \$d \$(cat \$d/vendor \$d/device 2>/dev/null); done"
adb shell cat /sys/class/net/wlan0/device/uevent
adb shell "dmesg | grep -i -E 'wifi|wlan|bcmdhd|dhd|rtl|ap6|sdio|bluetooth'"
# аудіо
adb shell cat /proc/asound/cards
adb shell ls -l /dev/snd
# UART: адреси портів і хто їх тримає
adb shell cat /proc/tty/driver/serial
adb shell "dmesg | grep -i -E 'ttyS|serial|uart|fiq'"
adb shell "ls -l /proc/[0-9]*/fd 2>/dev/null | grep ttyS"
# PMIC, регулятори, температура
adb shell "for r in /sys/class/regulator/*; do echo \$r \$(cat \$r/name 2>/dev/null); done"
adb shell "dmesg | grep -i -E 'rk808|rk818|act8846|syr82|pmic|tsadc'"
adb shell cat /sys/class/thermal/thermal_zone*/temp
# браузери (для шляху в)
adb shell "dumpsys package com.android.chrome | grep -E 'versionName|versionCode'"
adb shell "dumpsys package com.google.android.webview | grep -E 'versionName|versionCode'"
adb shell "dumpsys package com.android.webview | grep -E 'versionName|versionCode'"
adb shell "dumpsys webviewupdate | head -20"
# SELinux і su (для оцінки нових вимог до :serial і :updater)
adb shell getenforce
adb shell ls -l /system/xbin/su /system/bin/su
```
Окремо — фото плати R804 з обох боків у високій роздільності: маркування модуля Wi-Fi, мікросхеми тачу на шлейфі, eMMC і площадки біля неї (для maskrom), площадки debug UART.

## 5. Вплив на застосунок (якщо колись Android 10)

| Що | Android 6 (зараз) | Android 10 (PX5) |
|---|---|---|
| minSdk / targetSdk | 23 / 23 | **лишаються 23 / 23**: один APK на обидві ОС. На Android 10 попередження «застаріла версія» показується лише для target < 23. Overlay-типи `TYPE_SYSTEM_ALERT/PHONE` дозволені для target < 26 |
| `:serial` | `ttyS3` 777, SELinux Permissive | номер задає наш DTB (`serial3`). Потрібні права (`ueventd`) **і** SELinux (permissive через cmdline або правило). Перевірка сумісності `:app` незмінна |
| su / `:updater` | `su 0` для всіх застосунків | AOSP-`su` userdebug працює лише для `shell`/`root`, тож **`su 0` із застосунку не буде**. OTA — через priv-app з `INSTALL_PACKAGES` + `privapp-permissions-*.xml` (етап 4), або Magisk (з перерахунком хешу образу Rockchip). Р12.2 (відкритий su) фактично закривається сам |
| OTA системи | немає | немає: PX5 — заморожена збірка. Оновлюємо лише свої APK і, можливо, DTB/хук через `boot` вручну |
| Лаунчер | діалог «Завжди» / `pm disable` | `cmd package set-home-activity` / RoleManager — простіше провізіонування |
| TLS / П8 | старий CA-store, без `network_security_config` | CA 2020 і `network_security_config` — П8 спрощується |
| Р13 «центральна область» | overscan непридатний | є `am start --display`, freeform (опція розробника) і прихований `ActivityView` — **варто переглянути Р13** |
| YouTube Premium | Chrome 106 / Firefox 143 без оновлень | актуальний Chrome |

## 6. Висновок і умови для старту шляху а

Не зараз. Порядок:
1. **Зараз (до етапу 3):** §2.3 у складі С2-2 (Chrome 106 + Firefox 143), §4.1 офлайн, §4.2 на читання.
2. **Після v1:** окремий ADR (0003) з вибором між **а** і **г1**. Умови для **а**:
   - U-Boot з бекапу сумісний з методикою Citaq;
   - панель, тач і Wi-Fi ідентифіковані, драйвери є (або є план userspace-драйвера);
   - debug UART підключено;
   - навчальне відновлення через `UPD` + `rkdeveloptool` пройшло без запису;
   - свіжий бекап, перевірений за SHA-256.
3. Застосунок пишемо так, щоб він без змін працював і на Android 10: minSdk 23, без залежності від `su` у критичному шляху, порт задається конфігурацією.

> §6 — перша редакція. Після відповідей раунду 6 діє §7.

## 7. Пропозиція після відповідей замовника (раунд 6, 2026-12-27)

**Відповіді:**
1. YouTube Premium має працювати **роками**.
2. Апаратні роботи — не проблема. Бюджет не названо, тому даємо цінові рівні.
3. Оновлений Android як особиста доробка консолі (у репозиторії лише інструкція) — прийнятно.

### 7.1. «а» проти «г1» з горизонтом «роки» — чесно

| Критерій | а. PX5 Android 10 на R804 | г1. Новий пристрій з Android 14+ |
|---|---|---|
| Скільки ще житиме Chrome | поки Chromium підтримує API 29. Android 8/9 відрізали через ~7–8 років після релізу, тож для Android 10 (2019) кінець, імовірно, **2027–2028** **[?]** | Android 14 (2023) за тим самим темпом — орієнтовно **2030+** **[?]**. На сертифікованому планшеті з оновленнями ОС — ще довше |
| Оновлення безпеки | ніколи (збірка 2020) | SBC/AIO: рідко або ніколи, але база 2024–2025 рр. Samsung Tab S10+/Ultra: 7 років, щоквартально |
| Офіційний застосунок YouTube з Premium | можливий після стабу та виправлення серійного номера (як у Citaq), але пристрій не сертифіковано | сертифікований планшет — так, «з коробки». SBC/AIO без GMS — лише браузер **[?]** |
| Трудомісткість | 6–12 людино-тижнів + супровід, багато невідомих (U-Boot, панель, тач, Wi-Fi) | 3–8 людино-тижнів залежно від варіанта (§7.4) |
| Ризик для R804 | пишемо в eMMC (хоч і з відкатом) | **нульовий**: R804 не прошиваємо, лише від'єднуємо роз'єм |
| Гроші | ~0 + адаптер UART | від ~€100 до ~€1300 (§7.2) |
| **Підсумок для «років»** | **програє**: дорогий шлях до платформи, якій лишилось 1–2 роки | **виграє** |

### 7.2. Варіанти «г1» з цінами

Ціни орієнтовні, **[?]** — не перевірено (магазини недоступні з нашої мережі).

| # | Варіант | Android, джерело | Дисплей | Тач | UART до доріжки | Живлення / розмір | Ціна | root / OTA |
|---|---|---|---|---|---|---|---|---|
| **Т1** | **Samsung Galaxy Tab S10+ (12.4″) / S10 Ultra (14.6″)** на кронштейні замість родної панелі (панель і R804 лишаються в корпусі) | Android 14 з коробки, **7 поколінь ОС і 7 років оновлень безпеки** (щоквартально), Play-сертифікований (Samsung, SamMobile, 9to5Google) | власний AMOLED, 2800×1752 / 2960×1848 — не 15.6″ | власний | USB-C OTG → **ізольований USB-UART 5 В TTL** (FTDI/CP2102N/CH340) → роз'єм `TXD` клавіатури. Заряджання під час OTG — через USB-C хаб з PD **[?]** | зарядний USB-C PD від мережі | ~€800–1300 **[?]** | root немає й не потрібен: **Device Owner** (`dpm set-device-owner` через adb на чистому пристрої) → тиха установка APK, закріплений HOME, kiosk. Samsung має split-screen і pop-up (freeform) вікна |
| **Т2** | **Android 14 All-in-One 15.6″ 1920×1080** на RK3576 замість родної панелі: Jestone 15.6″ (настінний планшет), Giada AP708-156C, IEI AURA-W156-RK3576 (промисловий, COM-порт, IP65) | Android 14 від виробника (Newegg/Giada/IEI) | вбудований 15.6″ FHD | вбудований ємнісний 10 точок | USB-UART як Т1. В IEI є COM-порт (RS-232 — не TTL, потрібен перетворювач RS-232↔TTL) | IEI: 10–28 В DC, 12 В × 2.1 А; інші — адаптер **[?]**. Габарити треба звірити з корпусом | Jestone ~$415; Giada, IEI — під запит (≈$500–1000 **[?]**) | зазвичай userdebug/root або доступний adb root **[?]**. Без GMS → YouTube лише в браузері (Chrome APK або Fennec з F-Droid). OTA — Device Owner або priv-app |
| **Т3a** | **Плата RK3576 з Android 14 + родна панель R804**: Giada IB3-708 (3.5″, **2× dual-channel LVDS 24 біт**, HDMI) | Android 14 / Debian 12 (Giada) | LVDS напряму, якщо панель R804 LVDS. Ліміт «1920×1200@24 Гц» у специфікації треба уточнити для 60 Гц **[?]** | I²C-тач родного скла потребує драйвера в ядрі Android 14 (Goodix/ILITEK/FocalTech зазвичай є) **[?]**, або USB-контролер | рідний UART 3.3 В через **перетворювач рівнів** 3.3↔5 В (BSS138) або USB-UART | 12 В DC, 146×102 мм, пасивне охолодження | під запит, ≈$150–250 **[?]** | Rockchip SDK, зазвичай adb root; можна priv-app. Без GMS |
| **Т3b** | **Плата RK3576 з eDP + родна панель** (якщо панель eDP): Firefly ROC-RK3576-PC, Firefly AIO-3576JD4, Geniatech DB3576 | Android 14 (Firefly, Geniatech) | eDP 1.3 напряму (ROC-RK3576-PC — за специфікацією постачальника **[?]**), MIPI DSI, HDMI | як Т3a | як Т3a | 12 В. ROC-RK3576-PC — low-profile SBC | ROC-RK3576-PC $159–189, AIO-3576JD4 $199–229, DB3576 — під запит | як Т3a. Firefly-образи, як правило, з root **[?]** |
| **Т3c** (економ) | **Будь-яка плата з HDMI + універсальний контролер HDMI→LVDS/eDP під модель панелі**: наприклад, Radxa ROCK 3C (RK3566) | ROCK 3C — **Android 14** (матриця підтримки Radxa) | HDMI → плата-контролер (~€25–40, підбирається під модель матриці та її роз'єм) | лише USB-контролер під родне скло (якщо знайдеться) або нове USB-скло | USB-UART | 5 В USB-C для ROCK 3C + 12 В для контролера | ~€40–60 плата + €25–40 контролер + тач **[?]** | Radxa Android — adb root **[?]**. Без GMS |
| ✗ | Radxa ROCK 5B, Khadas Edge2, Orange Pi 5 Plus | офіційно лише Android 12 (11/12 для Edge2); eDP/LVDS немає, лише MIPI DSI і HDMI | — | — | — | — | $90–240 | **не рекомендуємо**: старіший Android і немає прямого інтерфейсу до панелі |

**Важливо про UART для всіх варіантів:**
- Лінк — 5 В TTL, 9600 8N1. Живлення клавіатури (DC_IN 9.68 В) **не використовуємо**.
- **Гальванічна розв'язка обов'язкова.** Новий пристрій живиться від власного мережевого адаптера. Земля консолі, ймовірно, пов'язана з MCB без розв'язки від мережі (`recon.md`). Без розв'язки — ризик контуру землі та пошкодження.
  - Як розв'язати: USB-ізолятор ADuM3160 (~€15) або ізольований USB-UART.
- **Не ріжемо родний кабель.** Робимо перехідник «роз'єм R804 `TX3 RX3 DC_IN RST GND` → USB-UART» (лише GND, TX, RX). Повернення до R804 — переткнути роз'єм.

### 7.3. Що треба знати про родну панель і тач (для Т3a–Т3c)

**Фото й маркування при відкритій консолі** (знімки різкі, з лінійкою в кадрі):
1. **Наклейка на звороті матриці** повністю, так щоб читалися модель (на кшталт `NV156FHM-…`, `LP156WF…`, `HSD156…`), виробник і ревізія. Модель панелі визначає інтерфейс, роз'єм, таймінги й підсвітку.
2. **Роз'єм на самій матриці:** загальний план і крупно, кількість пінів (eDP — зазвичай 30-pin I-PEX; LVDS — 30/40-pin).
3. **Шлейф дисплея** від матриці до R804 з обох кінців. Кількість жил і маркування на шлейфі.
4. **Роз'єм дисплея на R804** і шовкографія біля нього (`LVDS`, `EDP`, `MIPI`, `LCD`, назви пінів).
5. **Підсвітка:** окремий роз'єм або плата LED-драйвера, підписи пінів (`VLED`, `BL_EN`, `PWM`).
6. **Тач:** шлейф від скла; мікросхема контролера тачу на шлейфі або на малій платі (маркування Goodix `GT9…`, ILITEK, FocalTech `FT…`, EETI); куди він іде — у R804 (I²C) чи окремим USB-кабелем.
7. **Наклейки на склі тачу** або його шлейфі.
8. **Плата R804 з обох боків**, висока роздільність (модуль Wi-Fi, eMMC, кнопка `UPD`, площадки біля micro-USB).
9. **Роз'єм лінку до клавіатури на R804** (`TX3 RX3 DC_IN RST GND`): тип і крок (JST PH 2.0 / XH 2.54 / інше) — для перехідника.
10. **Корпус:** розміри вікна під екран і видимої області (мм), зовнішні габарити матриці (Ш×В×Г), вільна глибина за матрицею, як кріпиться матриця (гвинти, VESA), куди можна вивести 12 В адаптер.

**adb-команди (лише читання):** див. §4.2, блоки «панель і дисплей», «тач та інші I2C», «живий device tree». Офлайн-витяг DTB з бекапу — §4.1 (вузли `lvds`/`edp`/`dsi`, `display-timings`, `touchscreen@…`). Це підтверджує інтерфейс без розбирання. Фото потрібні все одно — для моделі матриці й роз'єму.

### 7.4. Рекомендований план

**Рекомендація.**
- **Основний варіант — Т1 (сертифікований планшет Samsung з 7 роками оновлень)** на кронштейні перед родним екраном. Він єдиний гарантує саме «роки»: оновлення ОС і безпеки, офіційний YouTube з Premium, Widevine L1 для Netflix.
- **Якщо екран має бути вбудованим у корпус** — Т2 (AIO 15.6″) або Т3a/Т3b (плата RK3576 + родна панель). Chrome житиме роками, але без оновлень безпеки й без сертифікації. Вибір між ними — після фото (§7.3).
- Порт «а» — **не робимо**.

**Кроки** (R804 не прошиваємо на жодному кроці):
1. **Дані** (0 €, ~1 вечір замовника): фото §7.3, adb §4.2, офлайн §4.1. Висновок: інтерфейс панелі і тачу, розміри корпусу.
2. **Вибір варіанта** за відповідями раунду 7 (нижче).
3. **Стенд поза консоллю:**
   - новий пристрій + ізолятор + USB-UART + перехідник на роз'єм `TXD`;
   - спершу **лише читання кадрів** `A5 … XOR`, потім команди (за правилами Р1: жодного автоматичного STOP).
4. **Софт** (паралельно з v1; ~3–4 людино-тижні для Т1/Т2, ~5–8 для Т3 з панеллю):
   - `:serial` з бекендом USB;
   - провізіонування Device Owner;
   - підвищення targetSdk;
   - спайк С3 (split-screen / pop-up вікна).
5. **Монтаж:** R804 лишається в корпусі, від'єднується лише роз'єм лінку (і, для Т3, шлейф панелі). Відкат за 5 хв: переткнути роз'єми.

**Бюджет:**

| Рівень | Склад | Орієнтовно |
|---|---|---|
| Економ | Т3c: ROCK 3C + контролер HDMI→LVDS/eDP + USB-тач + ізолятор + USB-UART + 12 В БЖ | **€100–180** **[?]** |
| Середній | Т3a/Т3b (плата RK3576 + родна панель) або Т2 Jestone-клас | **€250–500** **[?]** |
| Оптимальний для «років» | Т1: Galaxy Tab S10+ + кронштейн + USB-C хаб з PD + ізолятор + USB-UART | **€900–1200** **[?]** |
| Максимум | Т1 Ultra 14.6″ або Т2 промисловий IEI AURA-W156-RK3576 | **€1200–1500** **[?]** |

Спільна дрібниця для всіх рівнів: ізолятор ADuM3160 ~€15, USB-UART 5 В (FTDI TTL-232R-5V ~€20 або CP2102N ~€5), роз'єм-перехідник ~€3.

### 7.5. Що змінюється в ADR

| Тема | Зміна |
|---|---|
| `:serial` | інтерфейс `SerialPort` з двома бекендами:<br>• `NativeTty` (R804, `/dev/ttyS3`, JNI — як зараз);<br>• `UsbSerial` (Android USB Host API, бібліотека `usb-serial-for-android`, MIT — сумісна з Apache 2.0; FTDI/CP210x/CH34x).<br>Root не потрібен. Дозвіл на USB-пристрій — intent-filter `USB_DEVICE_ATTACHED` з фільтром VID/PID. Протокол, лінк і арбітр не змінюються |
| minSdk / targetSdk | **minSdk 23** лишається (R804 — запасний). **targetSdk піднімаємо до 34–35**, бо цього вимагають нові ОС (поріг установки, тиха самоустановка, foreground service types):<br>• overlay `TYPE_APPLICATION_OVERLAY` на API 26+;<br>• `foregroundServiceType="connectedDevice"`;<br>• `POST_NOTIFICATIONS` (API 33);<br>• обмеження фонових стартів.<br>Один APK для обох платформ |
| OTA | без su: **`:updater` = Device Owner** → `PackageInstaller` без участі користувача; HOME закріплює `addPersistentPreferredActivity`.<br>Самооновлення `:updater` і поведінку `setRequireUserAction` перевірити на цільовому пристрої **[?]**.<br>На R804 лишається поточна схема (su / priv-app) |
| Р12.2 (відкритий su) | на новому пристрої зникає: su немає. Ризик «застосунок з root керує полотном» знімається |
| Р13 | на великих екранах Android 12L+ є **split-screen** (`FLAG_ACTIVITY_LAUNCH_ADJACENT`), у Samsung — ще й **pop-up (freeform)** вікна. Ціль «чужий застосунок у центральному вікні без перекриття» **частково повертається** (YouTube поруч із нашою панеллю, а не під нею). Потрібен спайк С3 на вибраному пристрої.<br>Android 12+: непрозорий не-тач overlay (alpha > 0.8) блокує дотики під собою — відлік 3-2-1 робимо з alpha ≤ 0.8 |
| YouTube / акаунт | Т1: офіційний YouTube, вхід «телевізійним» акаунтом замовника. Т2/Т3: браузер (Chrome APK або Fennec з F-Droid), бо GMS немає |
| П8 (TLS) | на Android 14 знімається: сучасне сховище CA і `network_security_config` |
| R804 | лишається підтримуваною платформою (запасна), без прошивання |

### 7.6. Питання до замовника (раунд 7)
1. Чи має новий екран стояти **в корпусі консолі** замість родного 15.6″, чи прийнятний пристрій **на кронштейні** перед консоллю?
   Від цього залежить: Т1 (планшет із гарантованими оновленнями) чи Т2/Т3 (вбудований екран без оновлень безпеки).
2. Чи потрібні **офіційні застосунки** YouTube (і Netflix, Kinomap) з Play, чи достатньо YouTube у браузері?
   Від цього залежить: чи потрібен Play-сертифікований пристрій (Т1), чи підходять плати й AIO без GMS (Т2/Т3).
3. Яку суму ви готові витратити на залізо?
   Від цього залежить рівень у таблиці бюджету (§7.4).

## Джерела

- Citaq H10-3 → Android 10 (RK3368, PX5): https://github.com/Crux4000/citaq-h10-android10 (README, `docs/PORTING-NOTES.md`, `docs/RECOVERY.md`, `docs/INSTALL.md`, `docs/DEVICES.md`, `docs/HARDWARE.md`)
- Історія порту: https://www.hackster.io/crux4000/from-e-waste-order-terminal-to-home-assistant-kiosk-f9618b
- Прошивки PX5 Android 10 (сторонній архів): https://hal9k.ru/?page_id=7
- Rockchip kernel (RK3368 DTS у develop-4.4/4.19/5.10): https://github.com/rockchip-linux/kernel
- Rockchip u-boot (next-dev, rk3368): https://github.com/rockchip-linux/u-boot
- rkbin (RK3368 loader/ddr/usbplug/trust): https://github.com/rockchip-linux/rkbin
- rkdeveloptool: https://github.com/rockchip-linux/rkdeveloptool
- Chromium: Android 6 deprecated (M106 last): https://groups.google.com/a/chromium.org/g/chromium-dev/c/z_RvoPoIeoM
- Chromium: Android 7 deprecated (M119 last): https://groups.google.com/a/chromium.org/g/chromium-dev/c/B9AYI3WAvRo
- Chromium: Android 8/9 deprecated (M139 → Android 10): https://groups.google.com/a/chromium.org/g/chromium-dev/c/vEZz0721rUY
- Firefox: мінімум Android 8 з Firefox 144: https://blog.mozilla.org/futurereleases/2025/09/15/raising-the-minimum-android-version-for-firefox/
- Kiwi Browser (архів): https://github.com/kiwibrowser/src.next
- Google: вхід лише з підтримуваного браузера: https://support.google.com/accounts/answer/7675428
- YouTube: системні вимоги: https://support.google.com/youtube/answer/78358
- GeekBox / Orion R68 SDK 5.1 (історія): https://www.cnx-software.com/2015/12/11/light-biz-os-firmware-android-and-ubuntu-image-and-android-sdk-released-for-geekbox-rk3368/ , https://www.cnx-software.com/2015/08/08/tronsmart-orion-r68-rk3368-tv-box-firmware-and-android-sdk-released/
- Hammer Q.Vadis 10.0 (лише APK Kinomap): https://hammer.freshdesk.com/en/support/solutions/articles/75000115807-5163-q-vadis-10-0-kinomap-update
- Samsung Galaxy Tab S10+/Ultra — 7 років оновлень: https://www.sammobile.com/news/samsung-galaxy-tab-s10-plus-ultra-seven-years-updates , https://9to5google.com/2024/10/08/samsung-galaxy-tab-s10-updates/ , https://www.neowin.net/news/samsung-galaxy-tab-s10-series-will-receive-seven-years-of-security-updates-quarterly/
- Radxa: матриця підтримки ПЗ (ROCK 3C — Android 14, ROCK 3A — Android 11, ROCK 4D — Android 14): https://docs.radxa.com/en/software-support-matrix/rockchip ; ROCK 5B (Android 12, MIPI DSI): https://docs.radxa.com/en/rock5/rock5b/download
- Firefly ROC-RK3576-PC (Android 14, $159–189): https://www.cnx-software.com/2024/07/30/firefly-roc-rk3576-pc-low-profile-rockchip-rk3576-sbc-supports-ai-models-like-gemma-2b-llama2-7b-chatglm3-6b/ ; https://openelab.io/products/firefly-roc-rk3576-pc-rk3576-ai-sbc
- Firefly AIO-3576JD4 (Android 14, eDP, $199–229): https://www.cnx-software.com/2024/10/11/firefly-introduces-rockchip-rk3576-som-and-all-in-one-carrier-board-compatible-with-nvidia-jetson-orin-nano-and-orin-nx-modules/
- Geniatech DB3576 (Android 14, HDMI/eDP/MIPI DSI): https://file.geniatech.com/download/SBC/DB3576_specification_V1.3_EN.pdf
- Giada IB3-708 (RK3576, Android 14, 2× dual LVDS, 12 В): https://www.giadatech.com/products/index134.html
- Giada AP708-156C (15.6″ FHD, RK3576, Android 14): https://www.giadatech.com/vancheerfile/files/2026/7/AP708-156C-Product-SPEC.pdf
- IEI AURA-W156-RK3576 (15.6″ FHD, Android 14, COM, 10–28 В): https://www.ieiworld.com/en/product/contrast_xls.php?II=1136
- Jestone 15.6″ RK3576S Android 14 ($414.99): https://www.newegg.com/p/3C6-02VD-019Z8
- Khadas Edge2 (Android 11/12, MIPI DSI): https://www.khadas.com/edge2 ; Orange Pi 5 Plus (Android 12, MIPI DSI): https://www.tomshardware.com/uk/news/orange-pi-5-plus-rk3588
- Android 14 update ownership / тиха установка: https://source.android.com/docs/setup/create/app-ownership ; матриця мінімальних targetSdk: https://bayton.org/android/android-minimum-targetsdk-matrix/
