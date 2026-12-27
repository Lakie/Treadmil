# Treadmil

Відкрита консоль для бігової доріжки з планшетом на платі **R804** (Rockchip RK3368, Android 6.0.1), зокрема Hammer Q.Vadis 10.0. Замінює штатний застосунок: лаунчер на весь екран, керування доріжкою (старт, швидкість, нахил, стоп), профілі, історія тренувань, тонка панель поверх інших застосунків і оновлення через Wi-Fi з GitHub Releases.

**Безпека.** Ключ безпеки і кнопка «Стоп» доріжки працюють без планшета і завжди мають пріоритет. Застосунок ніколи не зупиняє полотно сам: при падінні, оновленні чи втраті зв'язку полотно лишається як було. Під час перших тестів на полотні нікого не повинно бути.

**Стан:** розробка (етапи 0–3 і 7 плану в ADR 0001). Стабільних релізів ще немає, є лише збірки розробки `dev-<гілка>`.

## Як це влаштовано

- Сервіс `TreadmillService` — єдиний власник UART `/dev/ttyS3` (9600 8N1) до плати клавіатури доріжки. Інші застосунки керують доріжкою лише через його AIDL-інтерфейс (`:api`) і з дозволу користувача.
- Окремий агент `:updater` бере підписані релізи з GitHub Releases і встановлює їх лише тоді, коли полотно стоїть.
- Kotlin, minSdk/targetSdk 23, нативний код лише `armeabi-v7a`. Релізи підписує GitHub Actions; ключі — лише в секретах.

## Документи

| Для кого | Що читати |
|---|---|
| Власник R804, який хоче встановити | [`docs/open-firmware/INSTALL.md`](docs/open-firmware/INSTALL.md) |
| Хто хоче власну збірку зі своїми ключами | [`docs/open-firmware/FORKING.md`](docs/open-firmware/FORKING.md) |
| Розробник: збірка, CI, ключі | [`docs/dev/build.md`](docs/dev/build.md), [`docs/dev/signing.md`](docs/dev/signing.md), [`docs/dev/known-debt.md`](docs/dev/known-debt.md) |
| Архітектура і рішення | [`docs/adr/0001-console-app-architecture.md`](docs/adr/0001-console-app-architecture.md) |
| Протокол клавіатура ⇄ консоль | [`docs/protocol/protocol.md`](docs/protocol/protocol.md) |
| Залізо і Android на R804 | [`docs/hardware/console-r804/android.md`](docs/hardware/console-r804/android.md), [`recon.md`](docs/hardware/console-r804/recon.md) |
| Зміни `/system` (етап 4, лише окремим рішенням) | [`docs/hardware/console-r804/stage4-system-procedure.md`](docs/hardware/console-r804/stage4-system-procedure.md) |

## Ліцензія

[Apache 2.0](LICENSE). Код і висновки — у репозиторії; чужі APK і образи прошивки сюди не кладемо.
