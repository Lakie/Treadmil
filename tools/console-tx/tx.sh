#!/bin/sh
# Тест передачі команд планшет -> клавіатура з самого планшета R804 (через adb).
# Формат кадру (з APK Bodi): A5 A8 SPD_H SPD_L INCL CMD MIN SEC DIST_H DIST_L HR XOR
# Запускати через busybox ash:  /data/local/tmp/busybox sh /data/local/tmp/tx.sh <режим>
#   listen            — 3 с читати порт (мають бути кадри a5 ...), нічого не передає
#   idle  [кадрів]    — порожні кадри (команда 0), за замовч. 25 (5 с)
#   stop              — команда STOP (2)
#   start [v×10] [с]  — START, чекати відлік (4 с), задати швидкість v командою 21 (≤ 4.0 км/год),
#                       тримати с секунд, потім STOP
#   incline [н] [с] [v×10] — START, відлік, швидкість v (≤ 4.0), нахил н % командою 22 (≤ 3),
#                       тримати с, нахил 0, STOP
#   abandon [v×10]    — контрольний тест П1: START, швидкість v, і скрипт ЗАМОВКАЄ без STOP.
#                       Полотно має їхати далі; зупиняти кнопкою Стоп або ключем.
# Змінні: DEV (за замовч. /dev/ttyS3), BB (busybox), DRY=1 — писати в файл замість порту.
BB=${BB:-/data/local/tmp/busybox}
DEV=${DEV:-/dev/ttyS3}
MAX_SPEED=40          # 4.0 км/год — запобіжник для тестів
PERIOD_US=200000      # як у штатному застосунку

die() { echo "ПОМИЛКА: $*"; exit 1; }

open_port() {
  if [ -n "$DRY" ]; then exec 3>>"$DEV"; return; fi
  exec 3<>"$DEV" || die "не відкрити $DEV"
  $BB stty -F "$DEV" 9600 cs8 -cstopb -parenb raw -echo -ixon -ixoff -crtscts || die "stty"
}

frame() {  # $1 швидкість×10, $2 нахил, $3 команда
  s=$1; i=$2; c=$3
  set -- 165 168 $(( (s >> 8) & 255 )) $(( s & 255 )) $(( i & 255 )) $c 0 0 0 0 0
  x=0; out=""
  for b in "$@"; do x=$(( x ^ b )); out="$out$(printf '\\%03o' "$b")"; done
  out="$out$(printf '\\%03o' "$x")"
  printf "$out" >&3
}

send() {   # $1 швидкість, $2 нахил, $3 команда, $4 кількість кадрів
  _cnt=$4
  while [ "$_cnt" -gt 0 ]; do
    frame "$1" "$2" "$3"
    [ -n "$DRY" ] || $BB usleep $PERIOD_US
    _cnt=$(( _cnt - 1 ))
  done
}

mode=${1:-}
case "$mode" in
  listen)
    [ -x "$BB" ] || die "немає $BB"
    $BB stty -F "$DEV" 9600 cs8 -cstopb -parenb raw -echo || die "stty"
    echo "Читаю $DEV 3 с…"
    $BB timeout 3 $BB cat "$DEV" > /data/local/tmp/rx.bin
    echo "отримано байтів: $($BB wc -c < /data/local/tmp/rx.bin)"
    $BB od -An -tx1 -w16 /data/local/tmp/rx.bin | $BB head -12
    ;;
  idle)
    open_port; n=${2:-25}
    echo "IDLE: $n порожніх кадрів"; send 0 0 0 "$n"; echo "готово"
    ;;
  stop)
    open_port
    echo "STOP"; send 0 0 2 2; send 0 0 0 10; echo "готово"
    ;;
  start)
    v=${2:-10}; t=${3:-5}
    [ "$v" -le "$MAX_SPEED" ] || die "швидкість $v > $MAX_SPEED (обмеження тесту)"
    [ "$v" -ge 10 ] || die "мінімум 10 (1.0 км/год)"
    open_port
    echo "START v=$v (×0.1 км/год), $t с"
    send "$v" 0 1 2
    echo "відлік 3-2-1…"
    send "$v" 0 0 20
    echo "SPEED $v (команда 21)"
    send "$v" 0 21 2
    send "$v" 0 0 $(( t * 5 ))
    echo "STOP"
    send 0 0 2 2
    send 0 0 0 10
    echo "готово"
    ;;
  incline)
    inc=${2:-2}; hold=${3:-15}; spd=${4:-10}
    [ "$inc" -le 3 ] || die "нахил $inc > 3 (обмеження тесту)"
    [ "$spd" -le "$MAX_SPEED" ] || die "швидкість $spd > $MAX_SPEED"
    open_port
    echo "START"; send "$spd" 0 1 2
    echo "відлік 3-2-1…"; send "$spd" 0 0 20
    echo "SPEED $spd"; send "$spd" 0 21 2; send "$spd" 0 0 10
    echo "INCLINE $inc (команда 22), $hold с"; send "$spd" "$inc" 22 2; send "$spd" "$inc" 0 $(( hold * 5 ))
    echo "INCLINE 0, 15 с"; send "$spd" 0 22 2; send "$spd" 0 0 75
    echo "STOP"; send 0 0 2 2; send 0 0 0 10
    echo "готово"
    ;;
  abandon)
    spd=${2:-40}
    [ "$spd" -le "$MAX_SPEED" ] || die "швидкість $spd > $MAX_SPEED"
    open_port
    echo "START"; send "$spd" 0 1 2
    echo "відлік 3-2-1…"; send "$spd" 0 0 20
    echo "SPEED $spd"; send "$spd" 0 21 2; send "$spd" 0 0 25
    echo "ПЕРЕДАЧУ ПРИПИНЕНО без STOP. Спостерігайте 30 с, потім зупиніть кнопкою Стоп або ключем."
    ;;
  *) sed -n '2,16p' "$0"; exit 1 ;;
esac
