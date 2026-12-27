# Встановлення Treadmil на консоль R804 (Hammer Q.Vadis 10.0)

Інструкція для власників бігових доріжок з консоллю на платі **R804** (Rockchip RK3368, Android 6.0.1), зокрема Hammer Q.Vadis 10.0. Treadmil — відкрита консоль доріжки (Apache 2.0): лаунчер, керування доріжкою, профілі, історія, оновлення через Wi-Fi з GitHub Releases. Архітектура — `docs/adr/0001-console-app-architecture.md`.

> **Стан на 2026-12-27.**
> - Стабільних релізів (`stable`, теги `vX.Y.Z`) **ще немає**. Є лише ковзні збірки розробки `dev-<гілка>`, і вони не для щоденного користування.
> - Автоматичної перевірки сумісності в застосунку ще немає (запланована, ADR Р12.1). Тому перевірку з розділу 3 виконайте вручну **до** встановлення.
> - Встановлення **не прошиває** планшет і не змінює `/system`. Зміни `/system` (етап 4) для інших власників не рекомендовано: це окрема процедура `docs/hardware/console-r804/stage4-system-procedure.md`.

## 1. Безпека доріжки — прочитати перед усім

- **Під час перших тестів на полотні нікого немає.** Стоїте поруч, **ключ безпеки — під рукою**. Ключ і фізична кнопка «Стоп» — єдина гарантована зупинка, вона працює без планшета.
- Застосунок **ніколи не зупиняє полотно сам**: ні при падінні, ні під час оновлення, ні при втраті зв'язку. Полотно лишається як було, зупинка — кнопкою «Стоп» або ключем. Так вирішено свідомо (ADR Р1, Р6).
- Релізна збірка одразу після встановлення відкриває порт `/dev/ttyS3` і раз на 200 мс шле в нього порожні кадри (без команд руху), як штатний планшет. На консолі з іншим протоколом це небезпечно, тому спершу розділ 3.
- Оновлення ставиться лише тоді, коли полотно стоїть. Якщо під час оновлення полотно запустили кнопками, клавіатура веде тренування сама.

## 2. Що потрібно

- Mac або Linux з `adb` (Android platform-tools) і `curl`. Для бекапу — ~8 ГБ вільного місця.
- Кабель USB до планшета (micro-USB OTG). Увімкнене налагодження: Налаштування › Про планшет › 7 разів «Номер збірки» → Параметри розробника › «Налагодження USB».
- Wi-Fi з інтернетом на планшеті (для оновлень) і правильна дата: з неправильною TLS не працює.
- Репозиторій: `git clone https://github.com/Lakie/Treadmil` (потрібні скрипти з `tools/`).

## 3. Перевірка сумісності (лише читання)

Ці команди нічого не змінюють. Якщо хоч один рядок не збігається з очікуваним — **не встановлюйте**, відкрийте issue з виводом (серійний номер, `cmdline` і повний `getprop` не публікуйте).

| Команда | Очікуваний вивід |
|---|---|
| `adb shell getprop ro.product.model` | `R804` |
| `adb shell getprop ro.board.platform` | `rk3368` |
| `adb shell getprop ro.build.version.release` | `6.0.1` |
| `adb shell getprop ro.build.version.sdk` | `23` |
| `adb shell getprop ro.build.type` | `userdebug` (для бекапу потрібен root через adb) |
| `adb shell getprop ro.product.cpu.abilist` | `armeabi-v7a,armeabi` **[?]**; головне — без `arm64-v8a` |
| `adb shell ls -l /dev/ttyS3` | `crwxrwxrwx system system 4, 67 … ttyS3` |
| `adb shell getenforce` | `Permissive` (в enforcing застосунок порт не відкриє) |
| `adb shell "su 0 id"` | `uid=0(root) …` |
| `adb shell ls -l /dev/block/platform/*/by-name/ \| grep -c mmcblk0p` | `15` (uboot … userdata) |

**Кадри клавіатури на `ttyS3`** (необов'язково, але найнадійніше). Доріжка увімкнена, полотно стоїть. Потрібен статичний `busybox` для ARMv7: у репозиторії його немає, ліцензія GPL, тож завантажте сам. Режим `listen` лише читає порт:
```sh
adb push busybox tools/console-tx/tx.sh /data/local/tmp/
adb shell "chmod 755 /data/local/tmp/busybox && /data/local/tmp/busybox sh /data/local/tmp/tx.sh listen"
```
Очікувано: «отримано байтів» — кілька сотень за 3 с, рядки по 16 байтів, кожен починається з `a5`. Якщо байтів 0 або рядки не з `a5` — протокол інший або доріжку не під'єднано, не встановлюйте.

## 4. Бекап — перед будь-якими змінами

Повна копія eMMC (~7,8 ГБ, приблизно година):
```sh
bash tools/r804-backup/backup.sh ~/r804-backup
```
- Скрипт можна перервати й запустити знову. Наприкінці він друкує SHA-256 образу. Збережіть його поруч з образом.
- Зробіть дві офлайн-копії. Образ містить ваші дані й серійний номер, тож нікуди його не публікуйте.
- Відновлення з образу — розділ 8.

Окремо запишіть те, що змінить провізіонування:
```sh
adb shell settings get secure install_non_market_apps > ~/r804-backup/unknown-sources.txt
adb shell pm list packages -3 > ~/r804-backup/packages-3rd-party.txt
```

## 5. Встановлення з релізу

Коли з'явиться stable (тег `vX.Y.Z`):
```sh
REL=https://github.com/Lakie/Treadmil/releases/latest/download
mkdir -p ~/treadmil && cd ~/treadmil
curl -LO $REL/treadmill-updater.apk -LO $REL/treadmill-app.apk -LO $REL/manifest.json
shasum -a 256 treadmill-*.apk          # має збігтися з sha256 у manifest.json
adb install -r treadmill-updater.apk   # СПЕРШУ агент оновлень
adb install -r treadmill-app.apk       # потім консоль
```
- Порядок важливий: на Android 6 консоль отримує дозвіл слати агенту «здорова» лише тоді, коли агент уже встановлений (`docs/dev/known-debt.md`). Перевірка: `adb shell dumpsys package io.github.lakie.treadmill | grep OTA_SIGNAL` → `granted=true`. Інакше перевстановіть консоль.
- До stable — лише для тих, хто тестує: `REL=https://github.com/Lakie/Treadmil/releases/download/dev-<тег гілки>` (тег — на сторінці Releases, правило — `docs/dev/build.md`).
- `INSTALL_FAILED_UPDATE_INCOMPATIBLE` означає, що вже стоїть збірка з іншим ключем (debug чи форк). Подробиці — `docs/dev/build.md`.

## 6. Провізіонування

Скрипт `tools/console-setup/` (ADR Р7.8) ще не написано, тому вручну:
```sh
APP=io.github.lakie.treadmill
UPD=io.github.lakie.treadmill.updater
adb shell appops set $APP SYSTEM_ALERT_WINDOW allow        # тонка панель поверх інших застосунків
adb shell dumpsys deviceidle whitelist +$APP               # Doze не присипляє сервіс доріжки
adb shell dumpsys deviceidle whitelist +$UPD
adb shell settings put secure install_non_market_apps 1    # «Невідомі джерела»: потрібні для оновлень (нижче)
adb shell ps | grep treadmill                              # має бути процес io.github.lakie.treadmill:link
```
- **HOME:** натисніть «Додому» → «Treadmil» → «Завжди». Скасувати: Налаштування › Застосунки › Treadmil › «Очистити типові налаштування».
- **«Невідомі джерела».** Агент оновлень зараз ставить нові версії через системне вікно встановлення: тихий спосіб через su на цій збірці заборонений (П7), а priv-app — це етап 4. Без «Невідомих джерел» вікно встановлення не відкриється. Ризик: так само простіше поставити будь-який сторонній APK. Не ставте APK з невідомих джерел.
- **Прибирання `/data` не входить** в інструкцію для інших власників. Штатні застосунки (зокрема застосунок виробника доріжки, якщо він у вас є) не видаляйте.

## 7. Перші запуски і оновлення

1. **Без доріжки:** Налаштування › Діагностика › «Емулятор». Перевірте «Старт» → відлік → біг → «Стоп» → підсумок.
2. **З доріжкою** (на полотні нікого, ключ під рукою): вимкніть «Емулятор». У діагностиці — порт «відкрито», зв'язок «є». Фізичні кнопки змінюють значення на екрані. Потім «Старт», швидкість ±, нахил ±, «Стоп» з екрана — спершу на малій швидкості.
3. **Оновлення:** значок «Treadmil OTA» показує версію, канал і журнал. Stable перевіряється раз на 4 години. Коли нова версія готова, кнопка «Встановити (доріжка стоїть)» відкриває системне вікно встановлення. Агент закриває його, щойно полотно рушило.
4. Перед кожним оновленням агент звіряє підпис маніфесту, sha256 і сертифікат APK. Чужу або пошкоджену збірку він не поставить.

## 8. Повернення до заводського стану

**Лише застосунки** (без відновлення образу):
```sh
adb shell dumpsys deviceidle whitelist -io.github.lakie.treadmill
adb shell dumpsys deviceidle whitelist -io.github.lakie.treadmill.updater
adb uninstall io.github.lakie.treadmill            # дані консолі (профілі, історія) зникнуть — спершу експорт
adb uninstall io.github.lakie.treadmill.updater
adb shell settings put secure install_non_market_apps "$(cat ~/r804-backup/unknown-sources.txt)"
```
Після видалення Android сам запропонує інший лаунчер (Launcher3). Права `ttyS3` встановлення не змінювало.

**Повністю з бекапу** — лише якщо планшет поводиться дивно чи не завантажується. Рівні відновлення (adb, Loader-режим кнопкою `UPD`, MaskROM, `rkdeveloptool`, `upgrade_tool`, RKDevTool) описано в `docs/hardware/console-r804/stage4-system-procedure.md`, розділ 7, і `docs/hardware/console-r804/android-upgrade.md` §3.1. Перед записом перевірте SHA-256 образу. Запис повного образу перезаписує все, зокрема `/data`.

## 9. Куди звертатися

Issue в репозиторії з виводом перевірок розділу 3 (без серійних номерів, MAC-адрес і повного `getprop`). Свою збірку з власними ключами описано в `docs/open-firmware/FORKING.md`.
