#!/bin/bash
# Повна копія eMMC планшета R804 шматками по 64 МБ з перевіркою розміру й повторами.
# Запуск (macOS/Linux):  bash tools/r804-backup/backup.sh ~/r804-backup
# Можна перервати й запустити знову — готові шматки пропускаються.
set -u
OUT="${1:-$HOME/r804-backup}"
DEV=/dev/block/mmcblk0
CHUNK_MB=64
CHUNK=$((CHUNK_MB * 1048576))
mkdir -p "$OUT/chunks" && cd "$OUT" || exit 1

fsize() { stat -f %z "$1" 2>/dev/null || stat -c %s "$1"; }

adb root >/dev/null; adb wait-for-device
TOTAL=$(adb shell "cat /sys/block/mmcblk0/size" | tr -d '\r')   # у секторах по 512
TOTAL=$((TOTAL * 512))
N=$(( (TOTAL + CHUNK - 1) / CHUNK ))
echo "eMMC: $TOTAL байт, шматків: $N"

for ((i = 0; i < N; i++)); do
  f=$(printf "chunk-%03d.bin" "$i")
  want=$CHUNK
  [ $((i + 1)) -eq "$N" ] && want=$((TOTAL - i * CHUNK))
  if [ -f "chunks/$f" ] && [ "$(fsize "chunks/$f")" -eq "$want" ]; then continue; fi
  for try in 1 2 3 4 5; do
    adb exec-out "dd if=$DEV bs=1048576 skip=$((i * CHUNK_MB)) count=$CHUNK_MB 2>/dev/null" > "chunks/$f.part"
    got=$(fsize "chunks/$f.part")
    if [ "$got" -eq "$want" ]; then mv "chunks/$f.part" "chunks/$f"; break; fi
    echo "  $f: отримано $got з $want, спроба $try — чекаю пристрій…"
    sleep 3; adb wait-for-device; adb root >/dev/null; adb wait-for-device
  done
  [ -f "chunks/$f" ] || { echo "НЕ ВДАЛОСЯ: $f. Запустіть скрипт ще раз."; exit 1; }
  printf "\r%3d/%d" $((i + 1)) "$N"
done
echo
echo "Збираю образ…"
cat chunks/chunk-*.bin > r804-mmcblk0.img
[ "$(fsize r804-mmcblk0.img)" -eq "$TOTAL" ] || { echo "Розмір образу не збігся!"; exit 1; }
shasum -a 256 r804-mmcblk0.img > r804-mmcblk0.img.sha256 2>/dev/null || sha256sum r804-mmcblk0.img > r804-mmcblk0.img.sha256
cat r804-mmcblk0.img.sha256
echo "Готово: $OUT/r804-mmcblk0.img ($TOTAL байт). Папку chunks/ після перевірки можна видалити."
