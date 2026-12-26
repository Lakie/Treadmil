#!/usr/bin/env python3
"""Логер ESP32-сніфера: друкує і зберігає рядки з порту у файл.

Використання:
    python3 sniff_log.py /dev/cu.usbserial-XXXX [--out logs/]

Під час запису:
    будь-який текст + Enter  → у лог іде мітка "# MARK <текст>" (напр. "ключ вийнято")
    !<команда> + Enter       → команда сніферу (напр. "!a", "!b 9600", "!f 8E1", "!s")
    На екрані — лише кадри, що змінились (у файл пишеться все). --all — показувати всі.
    Ctrl+C                   → вихід
"""
import argparse
import datetime as dt
import pathlib
import sys
import threading

import serial  # pip install pyserial


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("port")
    ap.add_argument("--baud", type=int, default=921600)
    ap.add_argument("--out", default="logs")
    ap.add_argument("--all", action="store_true",
                    help="виводити на екран усі кадри (за замовчуванням — лише ті, що змінились)")
    args = ap.parse_args()

    out_dir = pathlib.Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"sniff-{dt.datetime.now():%Y%m%d-%H%M%S}.log"
    log = path.open("w", encoding="utf-8", buffering=1)
    print(f"# запис у {path}", file=sys.stderr)

    port = serial.Serial(args.port, args.baud, timeout=0.2)
    lock = threading.Lock()
    last_payload = {}  # канал → байти останнього показаного кадру

    def show(line: str) -> bool:
        """У файл іде все; на екран — службові рядки й лише змінені кадри."""
        if args.all or line.startswith("#"):
            return True
        parts = line.split(" ", 3)  # канал, час, кількість, "| байти |ascii|"
        if len(parts) < 4 or parts[0] not in ("A", "B"):
            return True
        payload = parts[3].split("|")[1].strip() if "|" in parts[3] else parts[3]
        if last_payload.get(parts[0]) == payload:
            return False
        last_payload[parts[0]] = payload
        return True

    def write(line: str) -> None:
        stamp = dt.datetime.now().strftime("%H:%M:%S.%f")[:-3]
        with lock:
            log.write(f"{stamp} {line}\n")
            if show(line):
                print(f"{stamp} {line}", flush=True)

    def stdin_loop() -> None:
        for raw in sys.stdin:
            text = raw.strip()
            if not text:
                continue
            if text.startswith("!"):
                port.write((text[1:] + "\n").encode())
                write(f"# CMD {text[1:]}")
            else:
                write(f"# MARK {text}")

    threading.Thread(target=stdin_loop, daemon=True).start()

    buf = b""
    try:
        while True:
            buf += port.read(4096)
            *lines, buf = buf.split(b"\n")
            for ln in lines:
                write(ln.decode("utf-8", "replace").rstrip("\r"))
    except KeyboardInterrupt:
        pass
    finally:
        log.close()
        print(f"\n# збережено {path}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
