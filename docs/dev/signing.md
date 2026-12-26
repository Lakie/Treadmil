# Ключі підпису і секрети GitHub (macOS)

Потрібні два різні ключі (ADR 0001, Р2, Р7.3):

| Ключ | Для чого | Що буде при втраті |
|---|---|---|
| **Ключ підпису APK** (keystore) | Android оновлює застосунок лише APK з тим самим сертифікатом | оновити встановлені застосунки неможливо: лише видалення і встановлення заново, дані зникнуть. На Android 6 ротації ключа немає |
| **Ключ маніфесту OTA** (EC P-256) | планшет перевіряє, що `manifest.json` релізу підписаний вами | доведеться випустити збірку з новим публічним ключем і поставити її вручну (adb) |

Репозиторій публічний: **ключі, паролі, `.jks`, `.pem` ніколи не комітити** і не вставляти в issue, PR, чат чи логи. `.gitignore` уже відкидає `*.jks`, `*.keystore`, `*.p12`, `*.pem`, `*.key`, але покладатися на це не варто — тримайте ключі поза текою репозиторію.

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

Публічний ключ CI сам виводить з приватного і вшиває в APK. Якщо хочете збирати локально з тим самим ключем — візьміть рядок для `treadmill.otaManifestPubkey` (не секрет, його можна закомітити в `gradle.properties`):

```sh
openssl pkey -in ota-manifest.pem -pubout -outform DER | base64
```

## 4. Base64 для keystore

Секрети GitHub — текст, тому keystore кодуємо в base64 одним рядком і копіюємо в буфер:

```sh
base64 -i treadmil-release.jks | tr -d '\n' | pbcopy
```

## 5. Секрети в GitHub

Репозиторій › **Settings › Secrets and variables › Actions › New repository secret** (або в environment `release`, див. нижче):

| Секрет | Значення |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | вміст буфера з кроку 4 |
| `SIGNING_KEYSTORE_PASSWORD` | пароль сховища |
| `SIGNING_KEY_ALIAS` | `treadmil` |
| `SIGNING_KEY_PASSWORD` | пароль ключа (для PKCS12 — той самий) |
| `OTA_MANIFEST_PRIVATE_KEY` | увесь вміст `ota-manifest.pem` разом з рядками `-----BEGIN PRIVATE KEY-----` / `-----END PRIVATE KEY-----` (`pbcopy < ota-manifest.pem`) |

Після додавання очистіть буфер (`pbcopy < /dev/null`).

**Environment `release`.** Job релізу працює в environment `release` (GitHub створює його при першому запуску). Можна перенести секрети туди (Settings › Environments › release › Environment secrets) і обмежити *Deployment branches and tags* — тоді секрети отримає лише job релізу з дозволених гілок/тегів. *Required reviewers* не вмикайте, якщо потрібні автоматичні dev-збірки на кожен push: кожен запуск чекатиме ручного підтвердження.

Перевірка: зробіть push у гілку — у вкладці Actions має пройти `Build & Release`, а в Releases з'явитися pre-release `dev-<гілка>` з `treadmill-app.apk`, `manifest.json`, `manifest.json.sig`. Без секретів job `Sign + publish` пише «Реліз пропущено» і завершується успішно.

## 6. Резервні копії

Ключі існують лише у вас і в секретах GitHub, а із секретів GitHub їх прочитати назад неможливо.

- Покладіть `treadmil-release.jks`, `ota-manifest.pem` і паролі щонайменше у **два офлайн-місця**: наприклад, зашифрований образ диска (Дискова утиліта › Файл › Новий образ › Образ з теки, шифрування AES-256) на USB-носії + менеджер паролів, що підтримує вкладення.
- Перевірте, що копія відкривається: `keytool -list -keystore <копія>.jks`.
- Після створення копій видаліть ключі з `~/treadmil-keys` або тримайте теку в зашифрованому образі.
- Не кладіть ключі в iCloud Drive/Dropbox відкритим текстом.

## 7. Якщо ключ скомпрометовано

- **Ключ маніфесту:** згенеруйте новий (крок 3), замініть секрет, випустіть збірку і поставте її на планшет вручну (`adb install -r`), бо стара збірка не прийме маніфест з новим підписом.
- **Keystore:** видаліть секрети в GitHub, згенеруйте новий keystore; на планшеті — `adb uninstall`, потім встановлення нової збірки (дані застосунку зникнуть, перед цим експортуйте історію).
