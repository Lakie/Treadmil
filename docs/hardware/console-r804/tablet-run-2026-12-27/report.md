# Прогін чек-листа на планшеті R804, 27.12.2026

Планшет під'єднано лише до Mac; за словами замовника, до порту нічого не підключено. Пункти D не виконувалися. Нічого не прошивалося, `/system` не змінювався.

## Підсумок

| Крок | Результат |
|---|---|
| A. Встановлення `0.1.0-dev.57+776071d` (код 1057) | OK: sha256 обох APK збігаються з `manifest.json`, OTA_SIGNAL granted=true, процес `:link` є, FATAL і ANR немає |
| B. П7 | **FAIL**: `su 0` з uid застосунку — `su: not allowed` |
| B. П8 | OK лише із вбудованими коренями; із системними CA — FAIL |
| C. Емулятор | **Блокує баг UI**: екран не отримує оновлень стану. Сервіс і емулятор працюють |
| E. Лише читання | Зібрано; `/proc/config.gz` немає |

## Що виправити

1. **UI не оновлює стан, а головний потік UI крутиться в циклі.** `app/.../console/ConsoleRuntime.kt:92-95`:
   у `object : ITreadmillListener.Stub()` виклик `main.post { onState(s) }` за правилами Kotlin звертається до `onState` самого слухача, а не `ConsoleRuntime`. Кожне оновлення знову й знову ставить себе в чергу.
   - Симптоми: після «Старт» немає ні відліку, ні екрана тренування; перемикач емулятора після повторного входу показує OFF; UI у спокої займає 12–13 % CPU (одне ядро з восьми).
   - Правильний стан видно лише після перезапуску процесу UI, бо `s.state` під час підключення йде іншим шляхом.
   - Ймовірне виправлення: `this@ConsoleRuntime.onState(s)`. Не перевірено збіркою.
   - **Безпека:** на справжній доріжці полотно рухалося б, а екран показував би «Старт» без «Стоп». До виправлення пункти D не виконувати.
2. **П7: спосіб a (`su 0 pm install`) для OTA не працює** на цій збірці для uid застосунку. З adb shell `su 0` працює. Потрібен спосіб b або c (Р7.5).
3. **Релізна збірка за замовчуванням відкриває `/dev/ttyS3`** одразу після встановлення (`BootReceiver` → `лінк відкрито (TREADMILL)`), ще до першого запуску. За кодом вона також періодично передає кадри без команди. Тому обмеження «не відкривати порт» із завданням встановити APK несумісне: порт відкривав сам застосунок, доки не ввімкнули емулятор.
4. **C2 з чек-листа недосяжний:** під час бігу «Діагностика» заблокована («Налаштування — після тренування»), тож «Ключ вийняти» натиснути не можна.
5. **Верстка:** на екранах «Немає зв'язку» і «Ключ безпеки вийнято» текст притиснуто вліво, на червоному його обрізає рамка. Підпис «Налаштування» в меню переноситься на «Налаштуванн/я».
6. **SELinux:** доступ `untrusted_app` до `ttyS3` дозволено лише тому, що режим permissive (`avc: denied … permissive=1`).
7. Updater встановлено першим, тому дозвіл `TREADMILL_ADMIN` на той момент був невідомий (`Unknown permission` у logcat). Чи видано його потім, не перевірено.

## C. Що пройдено

Через баг 1 після кожної дії перезапускався лише процес UI (`su 0 kill <pid>`), сервіс `:link` з емулятором жив далі.

- Перемикання на емулятор: сервіс — `транспорт: EMULATOR`.
- «Старт»: біг пішов (1,0 км/год, 04:21, 0,07 км). **Відліку на екрані не було.**
- Завершення процесу UI біг не зупинило.
- «Стоп»: через кілька секунд стан «спокій». **Екран підсумку не з'явився**, запис в історії не перевірявся (профіль «Гість»).
- Ключ: біг запущено кнопкою «Старт» емулятора, потім «Ключ вийняти». Після перезапуску UI — «Вставте ключ безпеки», далі червоний екран. «Ключ на місці» повертає на лаунчер, підказка «Вставте ключ безпеки» лишається.
- «Ключ вставити»: чи спрацював дотик, не підтверджено — екран міг уже перекрити червоний.
- C3–C6 не виконувалися.

## E. Висновки

- Драйвери USB-мережі зареєстровані в ядрі (`/sys/bus/usb/drivers`): `r8152`, `ax88179_178a`, `asix`, `cdc_ether`, `rndis_host`, `cdc_ncm`. Підстави є і для варіанта A, і для B; з реальним адаптером не перевірено.
- Апаратні декодери: `OMX.rk.video_decoder.avc`, `.hevc`, `.vp8`.
- Аудіо: ES8316 і HDMI-I2S. A2DP у перших 80 рядках `audio_policy` не видно; BT-пристрій не під'єднано.

## Відхилення і стан планшета

- Релізу `dev-main` немає (є лише тег), тому взято ковзний реліз гілки.
- П8 перевстановив той самий APK.
- `adb root` виконано в кінці, після збору даних E.
- Планшет лишився в режимі емулятора, з новими застосунком і updater. Лаунчер за замовчуванням не вибирався.

## Знімки

- `01-no-link.png` — A: перший запуск, режим «доріжка» за замовчуванням, порт порожній
- `02-diagnostics-treadmill-mode.png` — Діагностика до перемикання
- `03-diagnostics-stale.png` — Діагностика вже після перемикання сервісу на EMULATOR: UI показує старий стан
- `04-home-emulator.png` — Лаунчер після перезапуску, емулятор
- `05-after-start-no-countdown.png` — Одразу після «Старт»: відлік не з'явився
- `06-running.png` — Той самий біг після перезапуску лише процесу UI (04:21)
- `07-after-stop-tap.png` — 1 с після «Стоп»
- `08-after-stop-ui-restart.png` — Після «Стоп» і перезапуску UI: спокій
- `09-settings-locked-running.png` — Діагностика під час бігу: кнопки емулятора заблоковано
- `10-key-pulled-home.png` — Ключ вийнято: «Вставте ключ безпеки»
- `11-key-removed-red.png` — Червоний екран
- `12-key-in-place.png` — Після «Ключ на місці»

## Додаток: повний вивід

### A. Встановлення, процеси, logcat

```text
$ adb install -r treadmill-updater.apk
treadmill-updater.apk: 1 file pushed, 0 skipped. 22.2 MB/s (1196156 bytes in 0.051s)
Performing Push Install
	pkg: /data/local/tmp/treadmill-updater.apk
Success
$ adb install -r treadmill-app.apk
treadmill-app.apk: 1 file pushed, 0 skipped. 21.2 MB/s (960012 bytes in 0.043s)
Performing Push Install
	pkg: /data/local/tmp/treadmill-app.apk
Success
$ dumpsys updater | grep OTA_SIGNAL
  Permission [io.github.lakie.treadmill.updater.permission.OTA_SIGNAL] (93f05bc):
    perm=Permission{efce945 io.github.lakie.treadmill.updater.permission.OTA_SIGNAL}
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL: prot=signature, INSTALLED
$ dumpsys app | grep OTA_SIGNAL
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL
      io.github.lakie.treadmill.updater.permission.OTA_SIGNAL: granted=true
$ versions
    versionCode=1057 targetSdk=23
    versionName=0.1.0-dev.57+776071d
    versionCode=1057 targetSdk=23
    versionName=0.1.0-dev.57+776071d
$ ps before launch
$ appops set
SYSTEM_ALERT_WINDOW: allow
$ launch
Events injected: 1
## Network stats: elapsed time=39ms (0ms mobile, 0ms wifi, 39ms not connected)
$ ps
u0_a71    3063  217   862848 28792 SyS_epoll_ 0000000000 S io.github.lakie.treadmill:link
u0_a71    3109  217   903012 45188            0000000000 R io.github.lakie.treadmill
u0_a64    3124  217   861488 30212 SyS_epoll_ 0000000000 S io.github.lakie.treadmill.updater
$ focus
  mCurrentFocus=Window{2ba174d u0 io.github.lakie.treadmill/io.github.lakie.treadmill.app.MainActivity}
$ ttyS3 fds
$ logcat -d -b crash
$ logcat treadmill|AndroidRuntime
12-27 02:14:21.179  2885  2885 D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<
12-27 02:14:21.201  2885  2885 D AndroidRuntime: CheckJNI is OFF
12-27 02:14:21.411  2885  2885 D AndroidRuntime: Calling main entry com.android.commands.pm.Pm
12-27 02:14:21.489  2574  2585 D DefContainer: Copying /data/local/tmp/treadmill-updater.apk to base.apk
12-27 02:14:21.700   438   540 I PackageManager.DexOptimizer: Running dexopt (dex2oat) on: /data/app/vmdl374618339.tmp/base.apk pkg=io.github.lakie.treadmill.updater isa=arm vmSafeMode=false debuggable=false oatDir = /data/app/vmdl374618339.tmp/oat bootComplete=true
12-27 02:14:26.429   438   540 W PackageManager: Unknown permission io.github.lakie.treadmill.permission.TREADMILL_ADMIN in package io.github.lakie.treadmill.updater
12-27 02:14:26.672  2885  2885 I AndroidRuntime: VM exiting with result code 0.
12-27 02:14:27.218  1553  1639 I Finsky  : [155] AIM: AppInfoManager-Perf > OnDeviceAppInfo > cacheHitCount=0, cacheMissCount=1. Missed  in cache (limit 10) : [io.github.lakie.treadmill.updater]
12-27 02:14:27.241  1061  2967 I FontLog : Package io.github.lakie.treadmill.updater has no metadata [CONTEXT service_id=132 ]
12-27 02:14:27.243  1061  2967 W GCM     : Unexpected forwarded intent: Intent { act=android.intent.action.PACKAGE_ADDED dat=package:io.github.lakie.treadmill.updater flg=0x4000010 pkg=com.google.android.gms cmp=com.google.android.gms/.chimera.PersistentIntentOperationService (has extras) }
12-27 02:14:27.250  1061  2965 W NetworkScheduler: Unexpected forwarded intent: Intent { act=android.intent.action.PACKAGE_ADDED dat=package:io.github.lakie.treadmill.updater flg=0x4000010 pkg=com.google.android.gms cmp=com.google.android.gms/.chimera.PersistentIntentOperationService (has extras) }
12-27 02:14:27.256  1553  1553 I Finsky  : [1] AIM: AppInfoCacheUpdater -> invalidating apps: [io.github.lakie.treadmill.updater]
12-27 02:14:27.259  1553  1639 I Finsky  : [155] AIM: AppInfoManager-Perf > OnDeviceAppInfo > cacheHitCount=0, cacheMissCount=1. Missed  in cache (limit 10) : [io.github.lakie.treadmill.updater]
12-27 02:14:27.426  1097  2959 I NearbyDiscovery: processGrantSlicePermission: io.github.lakie.treadmill.updater [CONTEXT service_id=265 ]
12-27 02:14:27.872  2957  2957 D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<
12-27 02:14:27.877  2957  2957 D AndroidRuntime: CheckJNI is OFF
12-27 02:14:28.004  2957  2957 D AndroidRuntime: Calling main entry com.android.commands.pm.Pm
12-27 02:14:28.034  2574  2585 D DefContainer: Copying /data/local/tmp/treadmill-app.apk to base.apk
12-27 02:14:28.234   438   540 I PackageManager.DexOptimizer: Running dexopt (dex2oat) on: /data/app/vmdl377027461.tmp/base.apk pkg=io.github.lakie.treadmill isa=arm vmSafeMode=false debuggable=false oatDir = /data/app/vmdl377027461.tmp/oat bootComplete=true
12-27 02:14:32.224   438   501 I ActivityManager: Force stopping io.github.lakie.treadmill appid=10071 user=-1: uninstall pkg
12-27 02:14:32.383   438   540 I PackageManager: Package io.github.lakie.treadmill codePath changed from /data/app/io.github.lakie.treadmill-1 to /data/app/io.github.lakie.treadmill-2; Retaining data and using new
12-27 02:14:32.385   438   540 W PackageManager: Code path for io.github.lakie.treadmill changing from /data/app/io.github.lakie.treadmill-1 to /data/app/io.github.lakie.treadmill-2
12-27 02:14:32.385   438   540 W PackageManager: Resource path for io.github.lakie.treadmill changing from /data/app/io.github.lakie.treadmill-1 to /data/app/io.github.lakie.treadmill-2
12-27 02:14:32.385   438   501 I ActivityManager: Force stopping io.github.lakie.treadmill appid=10071 user=-1: replace pkg
12-27 02:14:32.773   438   540 W PackageManager: Couldn't remove dex file for package:  at location /data/app/io.github.lakie.treadmill-1/base.apk, retcode=-1
12-27 02:14:32.773   438   540 I ActivityManager: Force stopping io.github.lakie.treadmill appid=10071 user=0: pkg removed
12-27 02:14:32.778  2957  2957 I AndroidRuntime: VM exiting with result code 0.
12-27 02:14:33.038  1553  1553 I Finsky  : [1] AIM: AppInfoCacheUpdater -> invalidating apps: [io.github.lakie.treadmill]
12-27 02:14:33.067  1553  1639 I Finsky  : [155] AIM: AppInfoManager-Perf > OnDeviceAppInfo > cacheHitCount=0, cacheMissCount=1. Missed  in cache (limit 10) : [io.github.lakie.treadmill]
12-27 02:14:33.161  1705  1773 I Finsky:background: [144] IQ:PSL: skipping onPackageRemoved(replacing=true) for untracked package=io.github.lakie.treadmill
12-27 02:14:33.318  1097  3057 I NearbyDiscovery: processGrantSlicePermission: io.github.lakie.treadmill [CONTEXT service_id=265 ]
12-27 02:14:33.319  1553  1553 I Finsky  : [1] AIM: AppInfoCacheUpdater -> invalidating apps: [io.github.lakie.treadmill]
12-27 02:14:33.321  1553  1620 I Finsky  : [143] AIM: AppInfoManager-Perf > OnDeviceAppInfo > cacheHitCount=0, cacheMissCount=1. Missed  in cache (limit 10) : [io.github.lakie.treadmill]
12-27 02:14:33.647   438  1352 I ActivityManager: Start proc 3063:io.github.lakie.treadmill:link/u0a71 for broadcast io.github.lakie.treadmill/.app.service.BootReceiver
12-27 02:14:33.664  1061  3030 I FontLog : Package io.github.lakie.treadmill has no metadata [CONTEXT service_id=132 ]
12-27 02:14:33.726  3080  3080 I treadmill-host: type=1400 audit(0.0:19): avc: denied { read write } for name="ttyS3" dev="tmpfs" ino=11436 scontext=u:r:untrusted_app:s0:c512,c768 tcontext=u:object_r:serial_device:s0 tclass=chr_file permissive=1
12-27 02:14:33.726  3080  3080 I treadmill-host: type=1400 audit(0.0:20): avc: denied { open } for path="/dev/ttyS3" dev="tmpfs" ino=11436 scontext=u:r:untrusted_app:s0:c512,c768 tcontext=u:object_r:serial_device:s0 tclass=chr_file permissive=1
12-27 02:14:33.726  3080  3080 I treadmill-host: type=1400 audit(0.0:21): avc: denied { ioctl } for path="/dev/ttyS3" dev="tmpfs" ino=11436 ioctlcmd=5401 scontext=u:r:untrusted_app:s0:c512,c768 tcontext=u:object_r:serial_device:s0 tclass=chr_file permissive=1
12-27 02:14:33.742  3063  3080 I TreadmillService: лінк відкрито (TREADMILL)
12-27 02:14:34.199  3060  3060 D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<
12-27 02:14:34.205  3060  3060 D AndroidRuntime: CheckJNI is OFF
12-27 02:14:34.333  3060  3060 D AndroidRuntime: Calling main entry com.android.commands.appops.AppOpsCommand
12-27 02:14:34.342  3060  3060 D AndroidRuntime: Shutting down VM
12-27 02:14:35.437  3090  3090 D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<
12-27 02:14:35.443  3090  3090 D AndroidRuntime: CheckJNI is OFF
12-27 02:14:35.569  3090  3090 D AndroidRuntime: Calling main entry com.android.commands.appops.AppOpsCommand
12-27 02:14:35.577  3090  3090 D AndroidRuntime: Shutting down VM
12-27 02:14:36.694  3099  3099 D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<
12-27 02:14:36.700  3099  3099 D AndroidRuntime: CheckJNI is OFF
12-27 02:14:36.836  3099  3099 D AndroidRuntime: Calling main entry com.android.commands.monkey.Monkey
12-27 02:14:36.901   438   460 I ActivityManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=0x10200000 cmp=io.github.lakie.treadmill/.app.MainActivity} from uid 2000 on display 0
12-27 02:14:36.945   438  1352 I ActivityManager: Start proc 3109:io.github.lakie.treadmill/u0a71 for activity io.github.lakie.treadmill/.app.MainActivity
12-27 02:14:36.957  3099  3099 I AndroidRuntime: VM exiting with result code 0.
12-27 02:14:37.341   438   501 I ActivityManager: Start proc 3124:io.github.lakie.treadmill.updater/u0a64 for broadcast io.github.lakie.treadmill.updater/.agent.HealthReceiver
12-27 02:14:37.456  3063  3074 I TreadmillService: ліміти профілю: 22.0 км/год, 15 %
12-27 02:14:37.918   438   522 I ActivityManager: Displayed io.github.lakie.treadmill/.app.MainActivity: +997ms
12-27 02:14:37.944   438   522 I WindowManager: Screen frozen for +947ms due to Window{6223a4c u0 Starting io.github.lakie.treadmill}
$ FATAL/ANR
```

### B. П7

```text
== П7: су і встановлення ==
Пристрій: R804 / Android 6.0.1 (API 23)
  ..   ro.debuggable=1 ro.secure=1 ro.build.type=userdebug
  ..   su: -rwsr-sr-x root     root        10176 2020-05-03 15:54 su 
  OK   su 0 з adb shell
  ..   перевіряю з uid 10061
  FAIL su 0 з uid застосунку (10061) відмовлено: su: not allowed — потрібен спосіб b або c
  OK   ro.debuggable=1 — pm install -r -d має дозволяти downgrade
  ..   реальне оновлення/відкат пропущено (передайте NEW.apk OLD.apk)
== Підсумок: OK 2, FAIL 1 ==
p7 rc=1
```

### B. П8

```text
treadmill-app.apk: 1 file pushed, 0 skipped. 27.2 MB/s (960012 bytes in 0.034s)
Success
Пакет: io.github.lakie.treadmill
Дата на планшеті: Sun Dec 27 02:15:42 GMT 2026 (неправильна дата ламає TLS — перевірте)
--- 1. Лише системне сховище CA ---
== П8: TLS ==
java.vendor=The Android Project java.vm.version=2.1.0
протоколи: SSLv3, TLSv1, TLSv1.1, TLSv1.2
шифри (з GCM/ECDHE): TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384, TLS_DHE_RSA_WITH_AES_256_GCM_SHA384, TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, TLS_DHE_RSA_WITH_AES_128_GCM_SHA256, TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA, TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384, TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA, TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384, TLS_ECDHE_PSK_WITH_AES_256_CBC_SHA, TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA
системних CA: 158
  CA 'USERTrust': 2
  CA 'DigiCert Global Root': 3
  CA 'ISRG Root': 0
  CA 'Sectigo': 0
  CA 'Baltimore': 1
OK   github.com HTTP 200 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
FAIL https://objects.githubusercontent.com/ <- javax.net.ssl.SSLHandshakeException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertificateException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.
FAIL https://release-assets.githubusercontent.com/ <- javax.net.ssl.SSLHandshakeException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertificateException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.
FAIL https://codeload.github.com/ <- javax.net.ssl.SSLHandshakeException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertificateException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.
OK   github.com HTTP 404 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
OK   github.com HTTP 302 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
FAIL https://codeload.github.com/Lakie/Treadmil/zip/refs/heads/main <- javax.net.ssl.SSLHandshakeException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertificateException: java.security.cert.CertPathValidatorException: Trust anchor for certification path not found. <- java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.
== РЕЗУЛЬТАТ: Є ПОМИЛКИ ==
--- 2. Системне + вбудовані корені :updater (BundledTrust) ---
== П8: TLS ==
java.vendor=The Android Project java.vm.version=2.1.0
протоколи: SSLv3, TLSv1, TLSv1.1, TLSv1.2
шифри (з GCM/ECDHE): TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384, TLS_DHE_RSA_WITH_AES_256_GCM_SHA384, TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, TLS_DHE_RSA_WITH_AES_128_GCM_SHA256, TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA, TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384, TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA, TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384, TLS_ECDHE_PSK_WITH_AES_256_CBC_SHA, TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA
системних CA: 158
  CA 'USERTrust': 2
  CA 'DigiCert Global Root': 3
  CA 'ISRG Root': 0
  CA 'Sectigo': 0
  CA 'Baltimore': 1
OK   github.com HTTP 200 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
OK   objects.githubusercontent.com HTTP 404 шифр=TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=ISRG Root X1,O=Internet Security Research Group,C=US"
OK   release-assets.githubusercontent.com HTTP 404 шифр=TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=ISRG Root X1,O=Internet Security Research Group,C=US"
OK   codeload.github.com HTTP 301 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=4 верхній видавець="CN=ISRG Root X1,O=Internet Security Research Group,C=US"
OK   github.com HTTP 404 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
OK   github.com HTTP 302 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=3 верхній видавець="CN=USERTrust ECC Certification Authority,O=The USERTRUST Network,L=Jersey City,ST=New Jersey,C=US"
OK   codeload.github.com HTTP 200 шифр=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 ланцюжок=4 верхній видавець="CN=ISRG Root X1,O=Internet Security Research Group,C=US"
== РЕЗУЛЬТАТ: OK ==
== ПІДСУМОК П8: система НЕ OK; система+вбудовані OK ==

Надішліть увесь вивід вище в чат. Рядки FAIL з SSLHandshakeException / CertPathValidatorException
означають, що потрібні вбудовані кореневі CA або Conscrypt (Р7.2).
p8 rc=0
```

### E. Лише читання (§9.3)

```text
$ kconfig grep

$ adb shell cat /proc/modules
pvrsrvkm 552890 26 - Live 0x0000000000000000 (O)

$ adb shell ls /system/lib/modules /vendor/lib/modules
optee.ko
optee_armtz.ko
pvrsrvkm.ko
rk29-ipp.ko
rk29-ipp.ko.3.0.101+
rk29-ipp.ko.3.0.36+
/vendor/lib/modules: No such file or directory

$ adb shell ls /sys/bus/usb/drivers
MOSCHIP usb-ethernet driver
aiptek
asix
ax88179_178a
catc
cdc_acm
cdc_eem
cdc_ether
cdc_mbim
cdc_ncm
cdc_subset
cdc_wdm
cx82310_eth
dm9601
dm9620
gl620a
gtco
hanwang
hso
hub
int51x1
ipheth
kalmia
kaweth
kbtab
net1080
option
pegasus
plusb
qmi_wwan
r8152
rndis_host
rtl8150
sierra_net
smsc75xx
smsc95xx
snd-usb-audio
trancevibrator
ums-alauda
ums-cypress
ums-datafab
ums-freecom
ums-isd200
ums-jumpshot
ums-karma
ums-onetouch
ums-sddr09
ums-sddr55
ums-usbat
ums_eneub6250
usb
usb-storage
usb_acecad
usbfs
usbhid
usblp
usbserial
usbserial_generic
uvcvideo
wacom
xpad
zaurus

$ adb shell ls /sys/module | grep -i -E 'usbnet|cdc|rndis|r8152|asix|ax88|smsc'
asix
cdc_ncm
rk3368_lcdc
smsc75xx
smsc95xx

$ adb shell ls /sys/class/net
lo
sit0
wlan0

$ adb shell ip link
1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc noqueue state UNKNOWN mode DEFAULT 
    link/loopback 00:00:00:00:00:00 brd 00:00:00:00:00:00
2: sit0: <NOARP> mtu 1480 qdisc noop state DOWN mode DEFAULT 
    link/sit 0.0.0.0 brd 0.0.0.0
3: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc pfifo_fast state UP mode DORMANT qlen 1000
    link/ether <redacted> brd ff:ff:ff:ff:ff:ff

$ adb shell ls /system/etc/permissions | grep -i -E 'ethernet|usb'
android.hardware.ethernet.xml
android.hardware.usb.accessory.xml
android.hardware.usb.host.xml

$ adb shell getprop | grep -i -E 'eth|usb'
[init.svc.up_eth0]: [stopped]
[persist.sys.usb.config]: [mtp,adb]
[ro.product.usbfactory]: [rockchip_usb]
[ro.tether.denied]: [false]
[sys.usb.config]: [mtp,adb]
[sys.usb.configfs]: [0]
[sys.usb.ffs.ready]: [1]
[sys.usb.state]: [mtp,adb]

$ adb shell ls /sys/bus/usb/devices
1-0:1.0
1-1
1-1:1.0
2-0:1.0
3-0:1.0
usb1
usb2
usb3

$ adb shell cat /sys/bus/usb/devices/*/product 2>/dev/null
USB2.0 Hub
EHCI Host Controller
Generic Platform OHCI controller
DWC OTG Controller

$ adb shell cat /system/etc/media_codecs.xml
<?xml version="1.0" encoding="utf-8" ?>
<!-- Copyright (C) 2014 Rockchip Electronics Co.Ltd
     Copyright (C) 2012 The Android Open Source Project

     Licensed under the Apache License, Version 2.0 (the "License");
     you may not use this file except in compliance with the License.
     You may obtain a copy of the License at

          http://www.apache.org/licenses/LICENSE-2.0

     Unless required by applicable law or agreed to in writing, software
     distributed under the License is distributed on an "AS IS" BASIS,
     WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
     See the License for the specific language governing permissions and
     limitations under the License.
-->

<!--
<!DOCTYPE MediaCodecs [
<!ELEMENT MediaCodecs (Decoders,Encoders)>
<!ELEMENT Decoders (MediaCodec*)>
<!ELEMENT Encoders (MediaCodec*)>
<!ELEMENT MediaCodec (Type*,Quirk*)>
<!ATTLIST MediaCodec name CDATA #REQUIRED>
<!ATTLIST MediaCodec type CDATA>
<!ELEMENT Type EMPTY>
<!ATTLIST Type name CDATA #REQUIRED>
<!ELEMENT Quirk EMPTY>
<!ATTLIST Quirk name CDATA #REQUIRED>
]>

There's a simple and a complex syntax to declare the availability of a
media codec:

A codec that properly follows the OpenMax spec and therefore doesn't have any
quirks and that only supports a single content type can be declared like so:

    <MediaCodec name="OMX.foo.bar" type="something/interesting" />

If a codec has quirks OR supports multiple content types, the following syntax
can be used:

    <MediaCodec name="OMX.foo.bar" >
        <Type name="something/interesting" />
        <Type name="something/else" />
        ...
        <Quirk name="requires-allocate-on-input-ports" />
        <Quirk name="requires-allocate-on-output-ports" />
        <Quirk name="output-buffers-are-unreadable" />
    </MediaCodec>

Only the three quirks included above are recognized at this point:

"requires-allocate-on-input-ports"
    must be advertised if the component does not properly support specification
    of input buffers using the OMX_UseBuffer(...) API but instead requires
    OMX_AllocateBuffer to be used.

"requires-allocate-on-output-ports"
    must be advertised if the component does not properly support specification
    of output buffers using the OMX_UseBuffer(...) API but instead requires
    OMX_AllocateBuffer to be used.

"output-buffers-are-unreadable"
    must be advertised if the emitted output buffers of a decoder component
    are not readable, i.e. use a custom format even though abusing one of
    the official OMX colorspace constants.
    Clients of such decoders will not be able to access the decoded data,
    naturally making the component much less useful. The only use for
    a component with this quirk is to render the output to the screen.
    Audio decoders MUST NOT advertise this quirk.
    Video decoders that advertise this quirk must be accompanied by a
    corresponding color space converter for thumbnail extraction,
    matching surfaceflinger support that can render the custom format to
    a texture and possibly other code, so just DON'T USE THIS QUIRK.

-->

<MediaCodecs>
    <Include href="media_codecs_google_audio.xml" />
    <Settings>
        <Setting name="max-video-encoder-input-buffers" value="4" />
        <Setting name="supports-multiple-secure-codecs" value="false" />
        <Setting name="supports-secure-with-non-secure-codec" value="false" />
    </Settings>
    <Decoders>
        <MediaCodec name="OMX.rk.video_decoder.avc" type="video/avc">
            <Limit name="size" max="4096x2160" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.m2v" type="video/mpeg2">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x8"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec> 
        <MediaCodec name="OMX.rk.video_decoder.vp8" type="video/x-vnd.on2.vp8">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>  
        <MediaCodec name="OMX.rk.video_decoder.h263" type="video/3gpp">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.m4v" type="video/mp4v-es">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.flv1" type="video/flv">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.mjpeg" type="video/mjpeg">
            <Limit name="size" max="1920x1088" min="176x144"/>
            <Limit name="alignment" value="8x8"/>
            <Limit name="block-size" value="16x16"/>
            <Limit name="blocks-per-second" max="244800" min="1"/>
            <Limit name="bitrate" range="1-10000000"/>
            <Feature name="adaptive-playback"/>
            <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
	<MediaCodec name="OMX.rk.video_decoder.hevc" type="video/hevc">
	    <Limit name="size" max="4096x2160" min="176x144"/>
	    <Limit name="alignment" value="8x8"/>
	    <Limit name="block-size" value="16x16"/>
	    <Limit name="blocks-per-second" max="244800" min="1"/>
	    <Limit name="bitrate" range="1-10000000"/>
	    <Feature name="adaptive-playback"/>
	    <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
    </Decoders>

    <Encoders>
        <MediaCodec name="OMX.rk.video_encoder.avc" type="video/avc" >
            <Limit name="size" min="176x144" max="1920x1088" />
            <Limit name="alignment" value="16x8" />
            <Limit name="bitrate" range="1-40000000" />
            <Feature name="bitrate-modes" value="VBR,CBR" />
	    <Limit name="concurrent-instances" max="32" />
        </MediaCodec>
    </Encoders>
    <Include href="media_codecs_rk_vpu.xml" />
    <Include href="media_codecs_google_video.xml" />
</MediaCodecs>

$ adb shell cat /system/etc/media_codecs_performance.xml
<?xml version="1.0" encoding="utf-8" ?>
<!-- Copyright 2015 The Android Open Source Project

     Licensed under the Apache License, Version 2.0 (the "License");
     you may not use this file except in compliance with the License.
     You may obtain a copy of the License at

          http://www.apache.org/licenses/LICENSE-2.0

     Unless required by applicable law or agreed to in writing, software
     distributed under the License is distributed on an "AS IS" BASIS,
     WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
     See the License for the specific language governing permissions and
     limitations under the License.
-->

<MediaCodecs>
    <Encoders>
        <MediaCodec name="OMX.rk.video_encoder.avc" type="video/avc" update="true">
            <Limit name="measured-frame-rate-320x240" range="376-376" />
            <Limit name="measured-frame-rate-720x480" range="149-149" />
            <Limit name="measured-frame-rate-1280x720" range="73-73" />
            <Limit name="measured-frame-rate-1920x1080" range="34-34" />
        </MediaCodec>
        <MediaCodec name="OMX.google.h263.encoder" type="video/3gpp" update="true">
            <Limit name="measured-frame-rate-176x144" range="727-727" />
        </MediaCodec>
        <MediaCodec name="OMX.google.mpeg4.encoder" type="video/mp4v-es" update="true">
            <Limit name="measured-frame-rate-176x144" range="719-719" />
        </MediaCodec>
        <MediaCodec name="OMX.google.vp8.encoder" type="video/x-vnd.on2.vp8" update="true">
            <Limit name="measured-frame-rate-320x180" range="589-589" />
            <Limit name="measured-frame-rate-640x360" range="204-204" />
            <Limit name="measured-frame-rate-1280x720" range="70-70" />
            <Limit name="measured-frame-rate-1920x1080" range="32-32" />
        </MediaCodec>
    </Encoders>
    <Decoders>
        <MediaCodec name="OMX.rk.video_decoder.avc" type="video/avc" update="true">
            <Limit name="measured-frame-rate-320x240" range="132-132" />
            <Limit name="measured-frame-rate-720x480" range="132-132" />
            <Limit name="measured-frame-rate-1280x720" range="132-132" />
            <Limit name="measured-frame-rate-1920x1080" range="90-90" />
            <Limit name="measured-frame-rate-3840x2160" range="30-30" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.vp8" type="video/x-vnd.on2.vp8" update="true">
            <Limit name="measured-frame-rate-320x180" range="500-500" />
            <Limit name="measured-frame-rate-640x360" range="387-387" />
            <Limit name="measured-frame-rate-1280x720" range="112-112" />
            <Limit name="measured-frame-rate-1920x1080" range="77-77" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.h263" type="video/3gpp" update="true">
            <Limit name="measured-frame-rate-176x144" range="132-132" />
            <Limit name="measured-frame-rate-352x288" range="132-132" />
        </MediaCodec>
        <MediaCodec name="OMX.rk.video_decoder.hevc" type="video/hevc" update="true">
            <Limit name="measured-frame-rate-352x288" range="130-130" />
            <Limit name="measured-frame-rate-720x480" range="130-130" />
            <Limit name="measured-frame-rate-1280x720" range="130-130" />
            <Limit name="measured-frame-rate-1920x1080" range="130-130" />
            <Limit name="measured-frame-rate-3840x2160" range="130-130" />
        </MediaCodec>
        <MediaCodec name="OMX.google.h264.decoder" type="video/avc" update="true">
            <Limit name="measured-frame-rate-320x240" range="556-556" />
            <Limit name="measured-frame-rate-720x480" range="132-132" />
            <Limit name="measured-frame-rate-1280x720" range="117-117" />
            <Limit name="measured-frame-rate-1920x1080" range="51-51" />
        </MediaCodec>
        <MediaCodec name="OMX.google.vp9.decoder" type="video/x-vnd.on2.vp9" update="true">
            <Limit name="measured-frame-rate-320x180" range="432-432" />
            <Limit name="measured-frame-rate-640x360" range="320-320" />
            <Limit name="measured-frame-rate-1280x720" range="107-107" />
            <Limit name="measured-frame-rate-1920x1080" range="94-94" />
        </MediaCodec>
    </Decoders>
</MediaCodecs>


$ adb shell dumpsys media.player | head -80
 0 registered handlers:
 No media recorder client

 Files opened and/or mapped:

$ adb shell cat /proc/asound/cards
 0 [RKES8316       ]: RK_ES8316 - RK_ES8316
                      RK_ES8316
 1 [RKHDMII2S      ]: RK-HDMI-I2S - RK-HDMI-I2S
                      RK-HDMI-I2S

$ adb shell dumpsys media.audio_flinger | head -80
Library loudness_enhancer
  Loudness Enhancer / The Android Open Source Project
    UUID: <redacted>
    TYPE: fe3199be-aed0-413f-87bb-11260eb63cf1
    apiVersion: 00020000
    flags: 00000008
Library downmix
  Multichannel Downmix To Stereo / The Android Open Source Project
    UUID: <redacted>
    TYPE: 381e49cc-a858-4aa2-87f6-e8388e7601b2
    apiVersion: 00020000
    flags: 00000008
Library visualizer
  Visualizer / The Android Open Source Project
    UUID: <redacted>
    TYPE: e46b26a0-dddd-11db-8afd-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000008
Library reverb
  Insert Preset Reverb / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 47382d60-ddd8-11db-bf3a-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000048
  Auxiliary Preset Reverb / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 47382d60-ddd8-11db-bf3a-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000001
  Insert Environmental Reverb / NXP Software Ltd.
    UUID: <redacted>
    TYPE: c2e5d5f0-94bd-4763-9cac-4e234d06839e
    apiVersion: 00020000
    flags: 00000048
  Auxiliary Environmental Reverb / NXP Software Ltd.
    UUID: <redacted>
    TYPE: c2e5d5f0-94bd-4763-9cac-4e234d06839e
    apiVersion: 00020000
    flags: 00000001
Library bundle
  Volume / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 09e8ede0-ddde-11db-b4f6-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000050
  Equalizer / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 0bed4300-ddd6-11db-8f34-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000048
  Virtualizer / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 37cc2c00-dddd-11db-8577-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000250
  Dynamic Bass Boost / NXP Software Ltd.
    UUID: <redacted>
    TYPE: 0634f220-ddd4-11db-a0fc-0002a5d5c51b
    apiVersion: 00020000
    flags: 00000248
Clients:
  pid: 438
Notification Clients:
  pid: 212
  pid: 438
  pid: 1971
Global session refs:
  session   pid count
        9   438     1
Hardware status: 0
Standby Time mSec: 3000

Output thread 0xf3d50008 type 0 (MIXER):
  Thread name: AudioOut_2
  I/O handle: 2
  TID: 561
  Standby: yes
  Sample rate: 44100 Hz
  HAL frame count: 512
  HAL format: 0x1 (pcm16)

$ adb shell dumpsys media.audio_policy | head -80
AudioPolicyManager: 0xaae13538
Command Thread: 0xaae13448
Tones Thread: 0xaae133d8
AudioCommandThread 0xaae13448 Dump
- Commands:
   Command Time        Wait pParam
  Last Command
   02      000036.827  0    0xaae53c50
AudioCommandThread 0xaae133d8 Dump
- Commands:
   Command Time        Wait pParam
  Last Command
     none

AudioPolicyManager Dump: 0xaae13538
 Primary Output: 2
 Phone state: 0
 Force use for communications 0
 Force use for media 10
 Force use for record 0
 Force use for dock 8
 Force use for system 0
 Force use for hdmi system audio 0
 TTS output not available

 Available output devices:
  Device 1:
  - id:  1
  - type: AUDIO_DEVICE_OUT_SPEAKER                        
  Device 2:
  - id:  5
  - type: AUDIO_DEVICE_OUT_WIRED_HEADSET                  

 Available input devices:
  Device 1:
  - id:  3
  - type: AUDIO_DEVICE_IN_BUILTIN_MIC                     
  - sampling rates: 8000, 11025, 16000, 22050, 32000, 44100, 48000
  - channel masks: 0x0010, 0x000c
  - formats: AUDIO_FORMAT_PCM_16_BIT
  Device 2:
  - id:  4
  - type: AUDIO_DEVICE_IN_REMOTE_SUBMIX                   
  - address: 0                               
  - sampling rates: 48000
  - channel masks: 0x000c
  - formats: AUDIO_FORMAT_PCM_16_BIT
  Device 3:
  - id:  7
  - type: AUDIO_DEVICE_IN_WIRED_HEADSET                   

HW Modules dump:
- HW Module 1:
  - name: primary
  - handle: 1
  - version: 2.0
  - outputs:
    output 0:
    - name: primary
    - sampling rates: 44100, 48000
    - channel masks: 0x0003
    - formats: AUDIO_FORMAT_PCM_16_BIT
    - flags: 0x0002
    - devices:
      Device 1:
      - type: AUDIO_DEVICE_OUT_EARPIECE                       
      Device 2:
      - type: AUDIO_DEVICE_OUT_SPEAKER                        
      Device 3:
      - type: AUDIO_DEVICE_OUT_WIRED_HEADSET                  
      Device 4:
      - type: AUDIO_DEVICE_OUT_WIRED_HEADPHONE                
      Device 5:
      - type: AUDIO_DEVICE_OUT_ALL_SCO                        
      Device 6:
      - type: AUDIO_DEVICE_OUT_AUX_DIGITAL                    
      Device 7:
      - type: AUDIO_DEVICE_OUT_SPDIF                          
    output 1:
    - name: spdif_passthrough

$ adb shell dumpsys bluetooth_manager | head -40
Bluetooth Status
  enabled: true
  state: 12
  address: <redacted>
  name: rk3368

Bonded devices:

Profile: BtGatt.GattService
  mAdvertisingServiceUuids:
  mMaxScanFilters: 0

GATT Client Map
  Entries: 1

  Application Id: 5
  UUID: <redacted>
  Connections: 0

GATT Server Map
  Entries: 0

GATT Handle Map
  Entries: 0
  Requests: 0

Profile: HeadsetService
  mCurrentDevice: null
  mTargetDevice: null
  mIncomingDevice: null
  mActiveScoDevice: null
  mMultiDisconnectDevice: null
  mVirtualCallStarted: false
  mVoiceRecognitionStarted: false
  mWaitingForVoiceRecognition: false
  StateMachine: HeadsetStateMachine:
 total records=2
 rec[0]: time=01-01 20:00:27.089 processed=Disconnected org=Disconnected dest=<null> what=10(0xa)
 rec[1]: time=01-01 20:00:27.089 processed=<null> org=Disconnected dest=<null> what=11(0xb)
curState=Disconnected
```
