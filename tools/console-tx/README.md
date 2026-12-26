# Тест передачі команд з планшета R804

`tx.sh` шле кадри формату Bodi (`docs/protocol/bodi-apk-analysis.md`) у порт планшета.
Перевірено лише генерацію байтів (DRY=1): `A5 A8 00 00 00 00 00 00 00 00 00 0D` — порожній кадр.

**Безпека:** на полотні нікого; ключ безпеки під рукою; швидкість у скрипті обмежена 2.0 км/год.
Сніфер ESP32 підключений і пише обидві лінії.

```bash
adb root && adb wait-for-device
adb shell "cp /data/media/0/preInstall/busybox-meefik_v1.31.1 /data/local/tmp/busybox && chmod 755 /data/local/tmp/busybox && /data/local/tmp/busybox | head -1"
adb push tools/console-tx/tx.sh /data/local/tmp/tx.sh
adb shell "/data/local/tmp/busybox sh /data/local/tmp/tx.sh listen"
adb shell "/data/local/tmp/busybox sh /data/local/tmp/tx.sh idle"
adb shell "/data/local/tmp/busybox sh /data/local/tmp/tx.sh stop"
adb shell "/data/local/tmp/busybox sh /data/local/tmp/tx.sh start 10 5"
```
Інший порт: `adb shell "DEV=/dev/ttyS1 /data/local/tmp/busybox sh /data/local/tmp/tx.sh listen"`.
