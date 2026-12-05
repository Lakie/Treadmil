#!/usr/bin/env python3
"""Логер ESP32-сніфера: друкує і зберігає рядки з порту у файл.

Використання:
    python3 sniff_log.py /dev/cu.usbserial-XXXX [--out logs/]

Під час запису:
    будь-який текст + Enter  → у лог іде мітка "# MARK <текст>" (напр. "ключ вийнято")
    !<команда> + Enter       → команда сніферу (напр. "!a", "!b 9600", "!f 8E1", "!s")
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
    args = ap.parse_args()

    out_dir = pathlib.Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"sniff-{dt.datetime.now():%Y%m%d-%H%M%S}.log"
    log = path.open("w", encoding="utf-8", buffering=1)
    print(f"# запис у {path}", file=sys.stderr)

    port = serial.Serial(args.port, args.baud, timeout=0.2)
    lock = threading.Lock()

    def write(line: str) -> None:
        stamp = dt.datetime.now().strftime("%H:%M:%S.%f")[:-3]
        with lock:
            log.write(f"{stamp} {line}\n")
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
