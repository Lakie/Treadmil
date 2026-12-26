#!/usr/bin/env python3
"""Розбір логу сніфера на кадри: стискає повтори, показує мітки й змінені байти.

    python3 frames.py logs/sniff-....log [--gap-ms 20] [--channel A]

Кадри збираються заново з байтів за часом пристрою, тож працює і зі старими логами,
де сніфер різав кадри на шматки. Рядок виводу:
    [час] ×N  A5 00 00 ... A5      — кадр, що повторився N разів поспіль
Байти, які змінилися відносно попереднього кадру, позначені *.
Для кадрів A5 + 14 + 1 перевіряється контрольна сума: останній байт = XOR перших 15.
"""
import argparse
import re
import sys

LINE = re.compile(r"^\S+ ([AB]) (\d+\.\d+) \d+ \| ([0-9A-F ]+?)\s+\|")
MARK = re.compile(r"^(\S+) # (MARK|CMD) (.*)$")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("log")
    ap.add_argument("--gap-ms", type=float, default=20.0)
    ap.add_argument("--channel", default="A")
    ap.add_argument("--decode", action="store_true",
                    help="додати розшифровку полів (протокол v0.4, docs/protocol/protocol.md)")
    args = ap.parse_args()
    gap = args.gap_ms / 1000

    events = []  # ("frame", t, bytes) | ("mark", text)
    cur, cur_t, last_t = [], None, None

    def close():
        nonlocal cur, cur_t
        if cur:
            events.append(("frame", cur_t, cur))
        cur, cur_t = [], None

    with open(args.log, encoding="utf-8", errors="replace") as f:
        for ln in f:
            m = MARK.match(ln)
            if m:
                events.append(("mark", f"{m.group(1)} {m.group(2)} {m.group(3)}"))
                continue
            m = LINE.match(ln)
            if not m or m.group(1) != args.channel:
                continue
            t = float(m.group(2))
            # Час кадру у логері — момент першого байта; байти всередині рядка йдуть з кроком,
            # якого ми не знаємо, тож розриви шукаємо лише між рядками.
            if last_t is not None and t - last_t > gap:
                close()
            if not cur:
                cur_t = t
            cur.extend(int(x, 16) for x in m.group(3).split())
            last_t = t
    close()

    prev, run, run_t = None, 0, None

    def flush_run():
        if prev is None:
            return
        out = []
        for i, b in enumerate(prev):
            changed = ref is not None and (i >= len(ref) or ref[i] != b)
            out.append(f"{b:02X}{'*' if changed else ' '}")
        chk = ""
        if len(prev) == 16 and prev[0] == 0xA5:
            x = 0
            for b in prev[:15]:
                x ^= b
            chk = "  xor ok" if x == prev[15] else f"  xor BAD (очік. {x:02X})"
        dec = ""
        if args.decode and len(prev) == 16 and prev[0] == 0xA5:
            d = prev
            dec = (f"  | v={d[3] / 10:4.1f} км/год  нахил={d[4]:2d}%  t={d[11]:02d}:{d[12]:02d}"
                   f"  s={d[13] * 100 + d[14]:5d} м  kcal={d[7]:3d}  пульс={d[8]:3d}{'♥' if d[10] else ' '}"
                   f"  стан={d[5]:02X}")
        print(f"[{run_t:10.3f}] ×{run:<5} {' '.join(out)}{chk}{dec}")

    ref = None
    for ev in events:
        if ev[0] == "mark":
            flush_run()
            if prev is not None:
                ref, prev, run = prev, None, 0
            print(f"---- {ev[1]}")
            continue
        _, t, fr = ev
        if fr == prev:
            run += 1
            continue
        flush_run()
        if prev is not None:
            ref = prev
        prev, run, run_t = fr, 1, t
    flush_run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
