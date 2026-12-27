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
- **Рекомендація:**
  1. зараз — дешеві перевірки браузера (шлях **в**, ≤ 1 день) і збір даних з планшета на читання;
  2. порт Android 10 (шлях **а**) — **після v1**, окремим ADR, лише якщо дані покажуть сумісність і пройде «навчальне відновлення» через maskrom;
  3. як рівноцінну альтернативу порахувати заміну Android-плати на сучасну (шлях **г1**).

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
