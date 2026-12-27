# Компаньйон: Raspberry Pi 4 → стрім у центральне вікно консолі R804

Етап 7 плану (ADR 0001, Р11, Р14.2–Р14.3).
- Pi відтворює YouTube у Chromium (kiosk) і стрімить свій екран зі звуком у застосунок на R804 (модуль `:companion`).
- Дотики з тачу R804 повертаються на Pi.
- Протокол описано в [PROTOCOL.md](PROTOCOL.md), перший запуск і заміри — у [docs/hardware/companion/spike-c4.md](../docs/hardware/companion/spike-c4.md).

> Стан: **на залізі не перевірено** (Pi ще не куплено). Сервіс керування покрито тестами на ПК, скрипти пройшли shellcheck. Місця, які треба перевірити на Pi, позначено **[?]**.

## Що всередині

| Шлях | Що |
|---|---|
| `install.sh` | ідемпотентне встановлення на Raspberry Pi OS Bookworm Lite 64-bit |
| `config/companion.conf` | налаштування → `/etc/companion/companion.conf` |
| `bin/companion-session` | клієнт X: Chromium `--kiosk` у циклі перезапуску |
| `bin/companion-stream` | GStreamer: `ximagesrc` → `v4l2convert` → `v4l2h264enc` + `pulsesrc` (монітор null-sink) → `opusenc` → `mpegtsmux` → `tcpserversink :5600` |
| `bin/companion-control`, `control/` | сервіс керування :5601 (Python 3 stdlib): дотики → `uinput`, режим звуку, URL, клавіші, ping |
| `systemd/` | `companion-session` (X + Chromium на tty7), `companion-stream`, `companion-control`, апаратний watchdog |
| `pipewire/` | віртуальний вихід `companion_stream` (режим звуку «Консоль») |
| `avahi/`, `udev/` | mDNS `_treadmill-companion._tcp`; доступ до `/dev/uinput` |

## Ключові рішення

- **X11 (Xorg на KMS), а не Wayland (cage/labwc).**
  - Для захоплення екрана під wlroots у GStreamer немає готового елемента: потрібен або `xdg-desktop-portal` з D-Bus-клієнтом, або `wf-recorder` з ffmpeg.
  - У X захоплення робить один стандартний `ximagesrc`, а дотики з `uinput` X бере через libinput сам.
  - Xvfb не підходить: він не читає пристрої вводу, тож дотики з `uinput` до нього не дійдуть.
- **HDMI увімкнено примусово без монітора:** `video=HDMI-A-1:1280x720@60D` у `cmdline.txt`. Так Chromium рендерить на GPU, а налагоджувальний монітор можна просто під'єднати. **[?]**: чи віддає KMS цей режим без EDID.
- **Xorg без root:** юніт `companion-session` відкриває logind-сесію на tty7 через `PAMName=login` + `TTYPath`, як у документації cage. **[?]**
- **Звук — PipeWire.** Типовий вихід — null-sink `companion_stream` з високим пріоритетом. Сервіс керування перемикає вихід через `pactl` і при втраті зв'язку повертає його на null-sink (тиша на Pi).
- **Стрім — MPEG-TS по TCP**, обґрунтування в PROTOCOL.md §1.
- **Перетворення кольору — апаратне** (`v4l2convert`, ISP). Якщо `BGRx` з `ximagesrc` він не приймає **[?]**, постав `COMPANION_CONVERTER=videoconvert` (CPU).

## Встановлення

```sh
sudo apt-get install -y git
git clone https://github.com/Lakie/Treadmil.git && cd Treadmil/companion
sudo ./install.sh            # повторний запуск після git pull безпечний
sudo reboot                  # перший раз: cmdline.txt і watchdog
```

**Ключі `install.sh`:**

| Ключ | Що робить |
|---|---|
| `--skip-apt` | без apt |
| `--no-network` | не чіпає мережу й hostname |
| `--no-hdmi-force` | не змінює `cmdline.txt` |
| `--hostname NAME` | інше ім'я хоста (типово `treadmill-companion`; лише `a-z0-9-`) |
| `--keep-hostname` | не змінювати ім'я хоста |
| `--overlay` | read-only корінь (див. нижче) |

**Перевірка після встановлення:**

```sh
systemctl status companion-session companion-stream companion-control
journalctl -u companion-stream -f
ffplay -fflags nobuffer -flags low_delay tcp://treadmill-companion.local:5600    # з ноутбука
printf '{"t":"hello","v":1}\n{"t":"ping","id":1}\n' | nc -q1 treadmill-companion.local 5601
```

**Перший вхід у Google** («телевізійний» акаунт). Пароль вводиться лише руками і нікуди не записується:
- найпростіше — під'єднати монітор, USB-клавіатуру й мишу до Pi;
- або ввести його з тачу R804 у застосунку, коли запрацює приймач.

## Мережа

- **Пряме з'єднання** (продукт): USB-Ethernet-адаптер на R804 ⇄ Ethernet Pi.
  - На Pi — статична адреса `192.168.77.2/24` без шлюзу й DNS (профіль NetworkManager `companion-direct`). В інтернет Pi виходить своїм Wi-Fi.
  - На R804 — `192.168.77.1/24`: через root при старті або через налаштування Ethernet в Android, якщо вони там є **[?]**.
  - Варіант: `COMPANION_DIRECT_DHCP=1` у конфігурації — тоді Pi роздає одну адресу без шлюзу (dnsmasq).
- **Домашній Wi-Fi** — лише для спайку С4. Адресу задає роутер, ім'я — `treadmill-companion.local` (mDNS).
  - Android 6 не розв'язує `.local`, тож на R804 вводимо IP.
- **Безпека.**
  - Типово сервіси слухають лише адресу прямого лінку: `COMPANION_LISTEN=192.168.77.2`. Прив'язка працює й без кабелю завдяки `net.ipv4.ip_nonlocal_bind=1`. Якщо в наявному conf стоїть `0.0.0.0`, `install.sh` попереджає.
  - Канал керування вимагає **токен сполучення** (`COMPANION_TOKEN`, генерується при першому встановленні). Подивитися його: `sudo grep COMPANION_TOKEN /etc/companion/companion.conf`. Той самий рядок вводиться на консолі (`CompanionConfig.token`). Стрім без автентифікації (див. PROTOCOL.md).
  - mDNS — лише на `COMPANION_MDNS_IFACES` (типово `eth0`), через avahi `allow-interfaces`.
  - Команда `url` приймає тільки `http(s)`.
  - DevTools Chromium слухає лише `127.0.0.1`. `--remote-debugging-pipe` тут не підходить: канал (fd 3/4) належить процесу, який запускає Chromium (`companion-session`), а URL відкриває окремий сервіс керування. Отже, будь-який локальний процес може керувати браузером. Пристрій однокористувацький; якщо це стане проблемою, треба переносити відкриття URL у процес-запускач.
  - Користувач `companion` не входить у групу `tty`. Окремого користувача для сервісу керування не роблю: йому потрібні сокет PipeWire і DevTools сесії `companion`, а з чужим користувачем це вимагає системного PipeWire або проміжного сокета. Для однопризначеного пристрою це складність без виграшу.

## Bluetooth компаньйона (режим звуку «Bluetooth компаньйона»)

Пару створюємо один раз:

```sh
sudo bluetoothctl
  power on
  scan on            # знайти MAC навушників
  pair AA:BB:CC:DD:EE:FF
  trust AA:BB:CC:DD:EE:FF
  connect AA:BB:CC:DD:EE:FF
```

Після цього `pactl list short sinks` (від імені користувача `companion`) показує `bluez_output.…`, і `audio.route companion_bt` проходить.

**[?]** WirePlumber вмикає BT лише в активній сесії seat0 — нею є kiosk-сесія на tty7.

## Read-only корінь (опційно)

Захищає карту від зносу і від пошкодження під час вимкнення живлення. Але:
- **Google-вхід живе в профілі Chromium.** Профіль `COMPANION_PROFILE_DIR` має лежати на окремому розділі, що лишається доступним для запису. Інакше після кожного перезавантаження вхід зникне.
- **Оновлення безпеки** (unattended-upgrades) в overlay теж губляться. Оновлювати так: вимкнути overlay → `apt full-upgrade` → увімкнути overlay. Як варіант — не вмикати overlay взагалі й покластися на high-endurance карту.

**Кроки:**
1. Зменшити кореневий розділ і створити третій розділ, наприклад 2 ГБ ext4, на ПК з `gparted` до першого завантаження.
2. Записати його в `/etc/fstab`: `LABEL=companion-data /var/lib/companion ext4 defaults,noatime 0 2`.
3. `sudo mkdir -p /var/lib/companion && sudo mount -a && sudo ./install.sh --overlay`. `install.sh` відмовиться вмикати overlay, якщо `/var/lib/companion` — не окремий розділ. Він також вимикає `apt-daily*.timer`: оновлення в overlay все одно зникли б після перезавантаження.
4. Вимкнути: `sudo raspi-config nonint do_overlayfs 1 && sudo reboot`.

## Відомі обмеження і що перевірити на Pi

- **Кодек YouTube.** Chromium на Pi декодує YouTube програмно. Якщо VP9/AV1 720p не тягне, можна поставити розширення, що просить у YouTube H.264 (h264ify, MIT). Встановлює людина вручну; спайк С4 покаже, чи це потрібно.
- **Захоплення.** `ximagesrc` читає кадр з GPU через XShm, і скільки це коштує CPU при 720p30, не виміряно **[?]**. Альтернатива — `kmsgrab` (ffmpeg).
- **Новий клієнт.** Він бачить картинку не раніше наступного IDR, тобто ≤ 1 с (PROTOCOL.md §1).
- **Режим «Bluetooth компаньйона».** Аудіодоріжка в стрімі лишається, але в ній тиша: перебудова конвеєра дала б ривок відео.
- **Оновлення компаньйона з GitHub Releases і власний watchdog стріму** (крім `Restart=always` і апаратного watchdog) — ще не зроблено.
