"""Touch frames (full pointer set) -> Linux multitouch protocol B events.

Pure logic: produces ``(type, code, value)`` tuples; the uinput module writes them.
"""

from __future__ import annotations

from typing import Dict, Iterable, List, Optional, Sequence, Tuple

from .protocol import NORM_MAX, Pointer

# linux/input-event-codes.h
EV_SYN = 0x00
EV_KEY = 0x01
EV_ABS = 0x03
SYN_REPORT = 0
BTN_TOUCH = 0x14A
ABS_X = 0x00
ABS_Y = 0x01
ABS_MT_SLOT = 0x2F
ABS_MT_POSITION_X = 0x35
ABS_MT_POSITION_Y = 0x36
ABS_MT_TRACKING_ID = 0x39
INPUT_PROP_DIRECT = 0x01

KEY_LEFTALT = 56
KEY_F5 = 63
KEY_LEFT = 105
KEY_RIGHT = 106

MAX_TRACKING_ID = 65535

Event = Tuple[int, int, int]


def scale(norm: int, size: int) -> int:
    """Map 0..NORM_MAX onto 0..size-1 (inclusive ends map to inclusive ends)."""
    if size <= 1:
        return 0
    return (norm * (size - 1) + NORM_MAX // 2) // NORM_MAX


class TouchMapper:
    """Keeps slot assignment between frames and emits only what changed."""

    def __init__(self, width: int, height: int, slots: int = 10) -> None:
        if width <= 0 or height <= 0 or slots <= 0:
            raise ValueError("width, height and slots must be positive")
        self.width = width
        self.height = height
        self.slots = slots
        self._slot_of: Dict[int, int] = {}  # client pointer id -> slot (insertion order = age)
        self._pos: Dict[int, Tuple[int, int]] = {}  # slot -> (x, y) in screen pixels
        self._next_tracking_id = 0
        self._touching = False
        self._primary: Optional[Tuple[int, int]] = None

    @property
    def active_slots(self) -> Dict[int, int]:
        return dict(self._slot_of)

    def _free_slot(self) -> Optional[int]:
        used = set(self._slot_of.values())
        for slot in range(self.slots):
            if slot not in used:
                return slot
        return None

    def _tracking_id(self) -> int:
        tid = self._next_tracking_id
        self._next_tracking_id = (tid + 1) % (MAX_TRACKING_ID + 1)
        return tid

    def apply(self, pointers: Sequence[Pointer]) -> List[Event]:
        events: List[Event] = []
        wanted = {p.id: p for p in pointers}

        for pid in [pid for pid in self._slot_of if pid not in wanted]:
            slot = self._slot_of.pop(pid)
            self._pos.pop(slot, None)
            events += [(EV_ABS, ABS_MT_SLOT, slot), (EV_ABS, ABS_MT_TRACKING_ID, -1)]

        for p in pointers:
            x, y = scale(p.x, self.width), scale(p.y, self.height)
            slot = self._slot_of.get(p.id)
            if slot is None:
                slot = self._free_slot()
                if slot is None:
                    continue  # more fingers than slots: ignore the extra ones
                self._slot_of[p.id] = slot
                events += [
                    (EV_ABS, ABS_MT_SLOT, slot),
                    (EV_ABS, ABS_MT_TRACKING_ID, self._tracking_id()),
                    (EV_ABS, ABS_MT_POSITION_X, x),
                    (EV_ABS, ABS_MT_POSITION_Y, y),
                ]
                self._pos[slot] = (x, y)
                continue
            old = self._pos.get(slot)
            if old == (x, y):
                continue
            events.append((EV_ABS, ABS_MT_SLOT, slot))
            if old is None or old[0] != x:
                events.append((EV_ABS, ABS_MT_POSITION_X, x))
            if old is None or old[1] != y:
                events.append((EV_ABS, ABS_MT_POSITION_Y, y))
            self._pos[slot] = (x, y)

        touching = bool(self._slot_of)
        if touching != self._touching:
            events.append((EV_KEY, BTN_TOUCH, 1 if touching else 0))
            self._touching = touching

        # Single-touch emulation for clients that only read ABS_X/ABS_Y: oldest contact.
        primary = self._pos[next(iter(self._slot_of.values()))] if self._slot_of else None
        if primary is not None and primary != self._primary:
            if self._primary is None or self._primary[0] != primary[0]:
                events.append((EV_ABS, ABS_X, primary[0]))
            if self._primary is None or self._primary[1] != primary[1]:
                events.append((EV_ABS, ABS_Y, primary[1]))
        self._primary = primary

        if events:
            events.append((EV_SYN, SYN_REPORT, 0))
        return events

    def release_all(self) -> List[Event]:
        return self.apply(())


def key_events(key: str) -> List[Event]:
    """Browser navigation shortcuts for the keyboard device. ``home`` is handled by the browser module."""

    def tap(*codes: int) -> List[Event]:
        out: List[Event] = []
        for c in codes:
            out += [(EV_KEY, c, 1), (EV_SYN, SYN_REPORT, 0)]
        for c in reversed(codes):
            out += [(EV_KEY, c, 0), (EV_SYN, SYN_REPORT, 0)]
        return out

    if key == "back":
        return tap(KEY_LEFTALT, KEY_LEFT)
    if key == "forward":
        return tap(KEY_LEFTALT, KEY_RIGHT)
    if key == "reload":
        return tap(KEY_F5)
    raise ValueError(f"no key mapping for {key!r}")


KEYBOARD_KEYS: Iterable[int] = (KEY_LEFTALT, KEY_LEFT, KEY_RIGHT, KEY_F5)
