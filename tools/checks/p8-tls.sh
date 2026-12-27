#!/usr/bin/env bash
# П8 (ADR 0001, Р7.2): чи платформний TLS Android 6 з'єднується з github.com і хостами активів
# (objects/release-assets.githubusercontent.com, codeload) і проходить редиректи прямих URL релізів.
#
#   tools/checks/p8-tls.sh treadmill-app.apk     # поставить APK і запустить перевірку
#   tools/checks/p8-tls.sh                       # якщо наш застосунок уже стоїть
#
# Перевірка — клас io.github.lakie.treadmill.updater.diag.TlsCheck з нашого APK, запущений через
# app_process (без UI і без порту доріжки). Планшет має бути в Wi-Fi з інтернетом.
set -u
ADB=${ADB:-adb}
APK=${1:-}

command -v "$ADB" >/dev/null || { echo "Немає adb у PATH (або задайте ADB=/шлях/до/adb)"; exit 2; }
"$ADB" get-state >/dev/null 2>&1 || { echo "Планшет не підключений по adb"; exit 2; }

if [ -n "$APK" ]; then
  [ -f "$APK" ] || { echo "Немає файлу $APK"; exit 2; }
  "$ADB" install -r "$APK" | tr -d '\r' | tail -1
fi

apk_path=""
for pkg in io.github.lakie.treadmill io.github.lakie.treadmill.debug; do
  p=$("$ADB" shell pm path "$pkg" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1)
  if [ -n "$p" ]; then apk_path=$p; echo "Пакет: $pkg"; break; fi
done
[ -n "$apk_path" ] || { echo "Наш застосунок не встановлено: передайте шлях до APK"; exit 2; }

echo "Дата на планшеті: $("$ADB" shell date | tr -d '\r') (неправильна дата ламає TLS — перевірте)"
"$ADB" shell "CLASSPATH=$apk_path app_process /system/bin io.github.lakie.treadmill.updater.diag.TlsCheck" | tr -d '\r'
status=${PIPESTATUS[0]}
echo
echo "Надішліть увесь вивід вище в чат. Рядки FAIL з SSLHandshakeException / CertPathValidatorException"
echo "означають, що потрібні вбудовані кореневі CA або Conscrypt (Р7.2)."
exit "$status"  # на Android 6 adb не передає код виходу — дивіться на рядки OK/FAIL
