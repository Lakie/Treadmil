#!/bin/sh
# Забрати журнал консолі з планшета по локальній мережі (docs/dev/debug-logs.md).
#   tools/fetch-logs.sh IP PIN          — zip журналів, розпакувати в ./treadmill-logs-<час>/
#   tools/fetch-logs.sh IP PIN tail     — дивитися наживо (Ctrl+C — вийти)
# IP і PIN — з екрана «Налаштування › Діагностика › Логи по мережі».
set -eu

if [ $# -lt 2 ]; then
    echo "використання: $0 IP PIN [tail]" >&2
    exit 2
fi
ip=$1
pin=$2
mode=${3:-logs}
base="http://$ip:8765"

if [ "$mode" = tail ]; then
    exec curl -sS -N --fail-with-body "$base/tail?pin=$pin"
fi

stamp=$(date +%Y%m%d-%H%M%S)
out="treadmill-logs-$stamp"
curl -sS --fail-with-body --connect-timeout 5 -o "$out.zip" "$base/logs?pin=$pin"
mkdir -p "$out"
unzip -q -o "$out.zip" -d "$out"
echo "Готово: $out/ ($(ls "$out" | tr '\n' ' '))"
