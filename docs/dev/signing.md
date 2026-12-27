# Ключі підпису і секрети GitHub (macOS)

Потрібні два різні ключі (ADR 0001, Р2, Р7.3):

| Ключ | Для чого | Що буде при втраті |
|---|---|---|
| **Ключ підпису APK** (keystore) | Android оновлює застосунок лише APK з тим самим сертифікатом | оновити встановлені застосунки неможливо: лише видалення і встановлення заново, дані зникнуть. На Android 6 ротації ключа немає |
| **Ключ маніфесту OTA** (EC P-256) | планшет перевіряє, що `manifest.json` релізу підписаний вами | доведеться випустити збірку з новим публічним ключем і поставити її вручну (adb) |

Репозиторій публічний: **ключі, паролі, `.jks`, `.pem` ніколи не комітити** і не вставляти в issue, PR, чат чи логи. `.gitignore` уже відкидає `*.jks`, `*.keystore`, `*.p12`, `*.pem`, `*.key`, але покладатися на це не варто — тримайте ключі поза текою репозиторію.

## Швидкий шлях: одна команда

```sh
brew install --cask temurin@17     # keytool, якщо JDK ще немає
brew install gh && gh auth login   # необов'язково: тоді секрети завантажаться самі
tools/release/gen-keys.sh          # або: tools/release/gen-keys.sh --dir ~/treadmill-keys --repo Lakie/Treadmil
```

Скрипт:
- генерує keystore (RSA 4096, ~35 років) і ключ маніфесту (EC P-256) з випадковими паролями в теці `~/treadmill-keys` (права 700/600); тека всередині git-репозиторію не приймається, наявні ключі не перезаписуються;
- якщо є авторизований `gh` — кладе 5 секретів в environment `release` (значення — через stdin, не в аргументах); якщо environment ще немає — підкаже створити його в UI або запропонує `gh api -X PUT repos/<repo>/environments/release`;
- попереджає, якщо такі ж ключі лежать серед секретів репозиторію;
- нічого секретного не друкує; показує лише відбиток сертифіката і публічний ключ маніфесту.

Після нього лишаються кроки 5.1 (Deployment branches and tags, Required reviewers), 5.2–5.4 і **офлайн-копія теки** (розділ 6). Без `gh` скрипт підкаже, які файли вставити в секрети вручну.

Нижче — те саме вручну.

## 1. Підготовка

```sh
mkdir -p ~/treadmil-keys && chmod 700 ~/treadmil-keys
cd ~/treadmil-keys
```

`keytool` іде з JDK (`brew install --cask temurin@17`), `openssl` (LibreSSL) уже є в macOS.

## 2. Keystore для підпису APK

```sh
keytool -genkeypair -v \
  -keystore treadmil-release.jks -storetype PKCS12 \
  -alias treadmil -keyalg RSA -keysize 4096 -validity 36500 \
  -dname "CN=Treadmil console"
```

- `keytool` спитає пароль сховища. Для PKCS12 пароль ключа збігається з паролем сховища — у секретах нижче вкажіть його двічі.
- Пароль — довгий випадковий, наприклад `openssl rand -base64 24`. Збережіть його в менеджері паролів.
- `-validity 36500` — 100 років: сертифікат, термін якого минув, теж зламає оновлення.

Перевірка і відбиток сертифіката (відбиток не секрет):

```sh
keytool -list -v -keystore treadmil-release.jks -alias treadmil | grep -E "SHA256|Valid"
```

## 3. Ключ маніфесту OTA (ECDSA P-256)

```sh
openssl ecparam -name prime256v1 -genkey -noout -out ota-manifest-ec.pem
openssl pkcs8 -topk8 -nocrypt -in ota-manifest-ec.pem -out ota-manifest.pem   # формат PKCS#8
rm ota-manifest-ec.pem
openssl pkey -in ota-manifest.pem -pubout -out ota-manifest.pub.pem           # публічна частина
chmod 600 ota-manifest.pem
```

Публічний ключ CI сам виводить з приватного і вшиває в APK. Порожній ключ у збірці означає, що OTA вимкнено. Якщо хочете збирати локально з тим самим ключем — візьміть рядок для `treadmill.otaManifestPubkey` (не секрет, його можна закомітити в `gradle.properties`):

```sh
openssl pkey -in ota-manifest.pem -pubout -outform DER | base64
```

## 4. Base64 для keystore

Секрети GitHub — текст, тому keystore кодуємо в base64 одним рядком і копіюємо в буфер:

```sh
base64 -i treadmil-release.jks | tr -d '\n' | pbcopy
```

## 5. Налаштування GitHub (у такій послідовності)

### 5.1. Environment `release` і його секрети

Секрети підпису зберігаються **лише в environment `release`**. Секрети рівня репозиторію (*Repository secrets*) для них **заборонені**: їх отримує будь-який workflow у репозиторії, зокрема pull request з його гілок. Workflow перевіряє це сам: якщо знайде ключі серед секретів репозиторію або організації, job `Plan release` впаде з поясненням.

1. **Settings › Environments › New environment** → назва `release` (якщо GitHub уже створив його під час першого запуску — відкрийте наявний).
2. **Deployment branches and tags → Selected branches and tags → Add deployment branch or tag rule**:
   - *Tag*: `v*` — stable-релізи;
   - *Branch*: `main`;
   - *Branch*: кожен шаблон гілок dev-каналу, наприклад `claude/**` (`**` — будь-яка вкладеність через `/`).
   Секрети отримає лише job релізу з цих гілок і тегів.
3. **Environment secrets › Add environment secret** — усі п'ять:

| Секрет | Значення |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | вміст буфера з кроку 4 |
| `SIGNING_KEYSTORE_PASSWORD` | пароль сховища |
| `SIGNING_KEY_ALIAS` | `treadmil` |
| `SIGNING_KEY_PASSWORD` | пароль ключа (для PKCS12 — той самий) |
| `OTA_MANIFEST_PRIVATE_KEY` | увесь вміст `ota-manifest.pem` разом з рядками `-----BEGIN PRIVATE KEY-----` / `-----END PRIVATE KEY-----` (`pbcopy < ota-manifest.pem`) |

   Після додавання очистіть буфер (`pbcopy < /dev/null`).
4. *Required reviewers* не вмикайте, якщо потрібні автоматичні dev-збірки на кожен push: кожен запуск чекатиме ручного підтвердження.
5. Перевірте, що в **Settings › Secrets and variables › Actions › Repository secrets** цих ключів немає.

**Обидва ключі або жоден.** Немає жодного з п'яти секретів — job `Sign + publish` пише «Реліз пропущено» і завершується успішно (так працює свіжий форк). Є лише частина — job падає: реліз без підпису маніфесту не публікується. Збірка з порожнім `OTA_MANIFEST_PUBKEY` означає **OTA вимкнено**: майбутній `:updater` не прийме жодного маніфесту, оновлення лише через adb.

### 5.2. Змінна `RELEASE_BRANCHES` — які гілки публікують dev-збірки

**Settings › Secrets and variables › Actions › Variables › New repository variable** `RELEASE_BRANCHES` — шаблони через пробіл, `*` збігається з будь-якими символами, зокрема `/`. Без змінної діє `main claude/*`. Push в інші гілки проходить лише CI, без релізу.

Тримайте цей список і правила *Deployment branches* з кроку 5.1 узгодженими. Якщо гілка є в `RELEASE_BRANCHES`, але не в правилах environment, GitHub не пустить job релізу до секретів і запуск буде червоним.

### 5.3. Rulesets: захист `main` і тегів `v*`

**Settings › Rules › Rulesets › New ruleset**:

1. **Branch ruleset** `protect-main`: *Enforcement status* = Active; *Target branches* → *Include default branch* (`main`); правила: **Restrict deletions**, **Block force pushes**. За бажанням — *Require a pull request before merging* і *Require status checks to pass* (`ci / Tests + debug APK`).
2. **Tag ruleset** `release-tags`: *Enforcement status* = Active; *Target tags* → *Include by pattern* `v*`; правила: **Restrict creations**, **Restrict updates**, **Restrict deletions**; *Bypass list* → **Repository admin** (тобто лише власник створює теги `v*`).
   Теги `dev-*` у ruleset не додавайте: workflow сам переміщує їх на новий коміт на кожен push (реліз оновлюється на місці, не видаляється).

Stable-реліз додатково перевіряє, що тег стоїть на коміті з `main`; інакше job падає.

### 5.4. Перевірка

Зробіть push у гілку зі списку `RELEASE_BRANCHES`. У вкладці Actions має пройти `Build & Release`, а в Releases з'явитися pre-release `dev-<гілка>` з `treadmill-app.apk`, `manifest.json.sig`, `manifest.json`. Stable: `git tag v0.1.0 <коміт з main> && git push origin v0.1.0`.

## 6. Резервні копії

Ключі існують лише у вас і в секретах GitHub, а із секретів GitHub їх прочитати назад неможливо.

- Покладіть `treadmil-release.jks`, `ota-manifest.pem` і паролі щонайменше у **два офлайн-місця**: наприклад, зашифрований образ диска (Дискова утиліта › Файл › Новий образ › Образ з теки, шифрування AES-256) на USB-носії + менеджер паролів, що підтримує вкладення.
- Перевірте, що копія відкривається: `keytool -list -keystore <копія>.jks`.
- Після створення копій видаліть ключі з `~/treadmil-keys` або тримайте теку в зашифрованому образі.
- Не кладіть ключі в iCloud Drive/Dropbox відкритим текстом.

## 7. Якщо ключ скомпрометовано

- **Ключ маніфесту:** згенеруйте новий (крок 3), замініть секрет в environment `release`, випустіть збірку і поставте її на планшет вручну (`adb install -r`), бо стара збірка не прийме маніфест з новим підписом.
- **Keystore:** видаліть секрети з environment `release`, згенеруйте новий keystore; на планшеті — `adb uninstall`, потім встановлення нової збірки (дані застосунку зникнуть, перед цим експортуйте історію).
