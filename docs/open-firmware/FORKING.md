# Форк Treadmil зі своїми ключами

Як зробити власну збірку консолі, яка підписується вашими ключами і оновлює планшети з релізів **вашого** репозиторію. Код правити не потрібно: усе задається параметрами збірки, секретами й змінними GitHub (ADR 0001, Р12.1).

Деталі тут не дублюються:
- параметри збірки і команди — `docs/dev/build.md` (розділ «Параметри збірки»);
- ключі, environment `release`, rulesets, резервні копії — `docs/dev/signing.md`;
- встановлення на планшет — `docs/open-firmware/INSTALL.md`.

## 1. Що визначає «чия» збірка

| Що | Де задається | Що станеться, якщо не змінити |
|---|---|---|
| Ключ підпису APK | секрети `SIGNING_*` в environment `release` форку | без секретів реліз пропускається (CI зелений, APK не публікуються) |
| Ключ маніфесту OTA | секрет `OTA_MANIFEST_PRIVATE_KEY`; публічна частина вшивається в APK (`treadmill.otaManifestPubkey`) | без нього OTA у збірці вимкнено |
| Репозиторій OTA | `treadmill.otaRepo` / `TREADMILL_OTA_REPO`; CI сам підставляє поточний репозиторій | локальна збірка дивитиметься в upstream |
| `applicationId` | `treadmill.applicationId` / `TREADMILL_APPLICATION_ID`; у CI — змінна репозиторію `TREADMILL_APPLICATION_ID` | той самий пакет, що в upstream (див. розділ 4) |
| Пакет агента | `treadmill.updaterApplicationId` / `TREADMILL_UPDATER_APPLICATION_ID`, за замовчуванням `<applicationId>.updater` | — |

Пріоритет значень: змінна середовища `TREADMILL_<КЛЮЧ>` > `-Ptreadmill.<ключ>` > `~/.gradle/gradle.properties` > `gradle.properties` у корені (`docs/dev/build.md`). Namespace коду (`io.github.lakie.treadmill`) від `applicationId` не залежить, змінювати його не треба.

## 2. Кроки

1. **Форк** на GitHub. У форку вкладка **Actions** за замовчуванням вимкнена — увімкніть її.
2. **Ключі:**
   ```sh
   tools/release/gen-keys.sh --repo <ви>/<форк>      # --repo завжди явно: інакше gh може взяти upstream
   ```
   Скрипт створить keystore і ключ маніфесту поза репозиторієм. Якщо є `gh`, він покладе п'ять секретів в environment `release` вашого форку. Решта — `docs/dev/signing.md`: кроки 5.1 (Deployment branches: `v*`, `main` і ваші dev-гілки), 5.2 (змінна `RELEASE_BRANCHES`), 5.3 (rulesets) і **розділ 6: дві офлайн-копії ключів**. Без keystore оновити встановлені застосунки неможливо, а на Android 6 ротації ключа немає.
3. **Змінні репозиторію** (Settings › Secrets and variables › Actions › Variables), за потреби:
   - `TREADMILL_APPLICATION_ID` — свій `applicationId` (розділ 4);
   - `RELEASE_BRANCHES` — гілки, що публікують dev-збірки (за замовчуванням `main claude/*`);
   - `CI_RUNS_ON` — власний раннер (`docs/dev/self-hosted-runner.md`), інакше `ubuntu-latest`.
4. **Локальна збірка з тими самими параметрами** (необов'язково). У `gradle.properties` форку або `~/.gradle/gradle.properties`:
   ```properties
   treadmill.otaRepo=<ви>/<форк>
   treadmill.otaManifestPubkey=<вміст ota-manifest.pub.b64 з теки ключів — не секрет>
   ```
   Ключ підпису — лише змінними середовища `TREADMILL_KEYSTORE_*`, `TREADMILL_KEY_*`, ніколи у файлах (`docs/dev/build.md`).
5. **Перевірка:** push у гілку зі списку `RELEASE_BRANCHES` → у Releases форку з'являється pre-release `dev-<гілка>` з `treadmill-app.apk`, `treadmill-updater.apk`, `manifest.json.sig`, `manifest.json`. У `manifest.json` поле `repo` — ваш форк. Stable: тег `vX.Y.Z` на коміті з `main` (`docs/dev/signing.md` 5.4).

## 3. Що зміниться для OTA

- Планшет з вашою збіркою читає маніфест **лише з `otaRepo`, вшитого в APK**, і приймає лише маніфест, підписаний **вашим** ключем. Збірки upstream він не прийме, і навпаки.
- Канали ті самі: `stable` — `releases/latest` вашого форку, тобто потрібні теги `vX.Y.Z`; `dev` — `dev-<гілка>`.
- `versionCode` у CI = `treadmill.versionCodeBase` + номер запуску workflow. У свіжому форку лічильник починається з 1, тому версії форку можуть бути меншими за upstream. На встановлення це не впливає: перехід між upstream і форком — це перевстановлення (нижче). Базу можна лише збільшувати.
- **Перехід планшета upstream ↔ форк** означає інший сертифікат. Android не оновить пакет поверх (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), тож потрібне видалення і встановлення заново, а профілі й історія зникнуть. Спершу експорт історії (`FileSink`, етап 5, коли буде), далі `INSTALL.md` розділи 8 → 5.
- **Якщо на планшеті виконано етап 4** (агент у `/system/priv-app`): оновлення агента з іншим ключем не встановиться поверх системної копії. Системну копію треба замінити тією ж процедурою (`docs/hardware/console-r804/stage4-system-procedure.md`, кроки 3–8). Імена пакетів, вписані в хук прав `ttyS3` (розділ 6.1 процедури), теж треба змінити на свої.
- Ключ маніфесту скомпрометовано або втрачено: `docs/dev/signing.md`, розділ 7.

## 4. `applicationId`: міняти чи ні

- **Той самий** (за замовчуванням): збірка форку замінює upstream лише через видалення. Двох консолей на планшеті одночасно бути не може — і це добре.
- **Свій** (наприклад, `io.github.<ви>.treadmill`): збірки upstream і форку можуть стояти поруч, що зручно для емулятора й розробки. Але **на консолі доріжки ніколи не тримайте обидві одночасно**: два сервіси відкриють `/dev/ttyS3` і обидва слатимуть кадри клавіатурі. Перед встановленням однієї видаліть іншу.
- Debug-збірка вже має суфікс `.debug` і ставиться поруч з релізною (`docs/dev/build.md`). Правило те саме: на доріжці — лише одна.

## 5. Безпека CI у публічному форку

Правила ті самі, що в upstream (ADR Р12.1, `docs/dev/signing.md` 5.1):
- секрети лише в environment `release`, не серед секретів репозиторію (workflow сам це перевіряє);
- PR з чужих форків секретів не отримують;
- ніякого `pull_request_target` з checkout коду PR;
- Actions закріплені за SHA.

## 6. Ліцензія

Apache 2.0: збережіть `LICENSE` і позначте у змінених файлах, що їх змінено. Чужі APK і прошивки (зокрема образи eMMC) у репозиторій не кладіть.
