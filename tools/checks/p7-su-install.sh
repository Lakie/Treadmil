#!/usr/bin/env bash
# П7 (ADR 0001, Р7.5 a, Р7.7): чи працює `su 0` із uid звичайного застосунку і чи дозволено
# `pm install -r -d` (downgrade) на цій збірці. Запускати на Mac/Linux з підключеним по adb планшетом.
#
#   tools/checks/p7-su-install.sh                      # перевірки su і властивостей
#   tools/checks/p7-su-install.sh NEW.apk OLD.apk      # + реальне оновлення і відкат тестовим APK
#
# NEW.apk і OLD.apk — дві збірки ОДНОГО пакета з одним ключем, NEW.versionCode > OLD.versionCode
# (наприклад, два debug-APK з артефактів CI). Скрипт ставить NEW, потім відкочує на OLD з -d;
# тестовий пакет лишається встановленим (видалити: adb uninstall <пакет>). Полотно доріжки не
# чіпається: скрипт не відкриває порт.
#
# Обмеження: «uid застосунку» тут імітується через `su <uid>` з root. uid справжній, але контекст
# SELinux лишається від shell/su, а не untrusted_app, тож OK тут — сильна ознака, не доказ.
# Остаточно П7 підтвердить перше справжнє OTA-встановлення агентом (журнал на його сторінці).
# Нічого секретного не виводить.
set -u

ADB=${ADB:-adb}
NEW_APK=${1:-}
OLD_APK=${2:-}
pass=0
fail=0

ok()   { echo "  OK   $*"; pass=$((pass + 1)); }
bad()  { echo "  FAIL $*"; fail=$((fail + 1)); }
info() { echo "  ..   $*"; }
sh_()  { "$ADB" shell "$@" 2>&1 | tr -d '\r'; }

command -v "$ADB" >/dev/null || { echo "Немає adb у PATH (або задайте ADB=/шлях/до/adb)"; exit 2; }
"$ADB" get-state >/dev/null 2>&1 || { echo "Планшет не підключений по adb"; exit 2; }

echo "== П7: су і встановлення =="
echo "Пристрій: $(sh_ getprop ro.product.model) / Android $(sh_ getprop ro.build.version.release) (API $(sh_ getprop ro.build.version.sdk))"
debuggable=$(sh_ getprop ro.debuggable)
info "ro.debuggable=$debuggable ro.secure=$(sh_ getprop ro.secure) ro.build.type=$(sh_ getprop ro.build.type)"
info "su: $(sh_ 'ls -l /system/xbin/su /system/bin/su 2>/dev/null' | tr '\n' ' ')"

# 1. su 0 з adb shell (uid shell)
if [ "$(sh_ 'su 0 id -u' | tail -1)" = "0" ]; then ok "su 0 з adb shell"; else bad "su 0 з adb shell: $(sh_ 'su 0 id')"; fi

# 2. su 0 з uid застосунку. Беремо uid встановленого стороннього застосунку (або 10999)
#    і з root переходимо в нього, а звідти просимо su 0 — так само, як це зробить :updater.
app_uid=$(sh_ "dumpsys package | grep -m1 -E 'userId=1[0-9]{4}' | sed -E 's/.*userId=([0-9]+).*/\1/'")
case "$app_uid" in (1[0-9][0-9][0-9][0-9]) ;; (*) app_uid=10999 ;; esac
info "перевіряю з uid $app_uid"
inner=$(sh_ "su 0 su $app_uid sh -c 'id -u; su 0 id -u' 2>&1")
first=$(printf '%s\n' "$inner" | sed -n 1p)
second=$(printf '%s\n' "$inner" | sed -n 2p)
if [ "$first" != "$app_uid" ]; then
  bad "не вдалося перейти в uid $app_uid з root: $(printf '%s' "$inner" | tr '\n' ' ')"
elif [ "$second" = "0" ]; then
  ok "su 0 з uid застосунку ($app_uid) — спосіб a (Р7.5) працює"
else
  bad "su 0 з uid застосунку ($app_uid) відмовлено: $(printf '%s' "$inner" | sed 1d | tr '\n' ' ') — потрібен спосіб b або c"
fi

# 3. downgrade: PackageManager на API 23 дозволяє -d лише при ro.debuggable=1 або debuggable-APK.
if [ "$debuggable" = "1" ]; then ok "ro.debuggable=1 — pm install -r -d має дозволяти downgrade"; else bad "ro.debuggable=$debuggable — downgrade release-APK буде заборонено"; fi

# 4. Реальна перевірка встановлення і відкату з uid застосунку (необов'язково)
if [ -n "$NEW_APK" ] && [ -n "$OLD_APK" ]; then
  for f in "$NEW_APK" "$OLD_APK"; do [ -f "$f" ] || { echo "Немає файлу $f"; exit 2; }; done
  tmp=/data/local/tmp/p7-check
  sh_ "rm -rf $tmp; mkdir -p $tmp; chmod 777 $tmp" >/dev/null
  "$ADB" push "$NEW_APK" "$tmp/new.apk" >/dev/null && "$ADB" push "$OLD_APK" "$tmp/old.apk" >/dev/null
  sh_ "chmod 644 $tmp/*.apk" >/dev/null
  r=$(sh_ "su 0 su $app_uid sh -c 'su 0 pm install -r $tmp/new.apk'")
  if printf '%s' "$r" | grep -q '^Success'; then ok "pm install -r (через su з uid застосунку)"; else bad "pm install -r: $(printf '%s' "$r" | tr '\n' ' ')"; fi
  r=$(sh_ "su 0 su $app_uid sh -c 'su 0 pm install -r -d $tmp/old.apk'")
  if printf '%s' "$r" | grep -q '^Success'; then ok "pm install -r -d (відкат)"; else bad "pm install -r -d: $(printf '%s' "$r" | tr '\n' ' ')"; fi
  info "тестовий пакет лишився встановленим; видалити: adb uninstall <пакет>"
  sh_ "rm -rf $tmp" >/dev/null
else
  info "реальне оновлення/відкат пропущено (передайте NEW.apk OLD.apk)"
fi

echo "== Підсумок: OK $pass, FAIL $fail =="
[ "$fail" -eq 0 ]
