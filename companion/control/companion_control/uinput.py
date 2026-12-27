"""Virtual input devices via /dev/uinput (stdlib only: fcntl.ioctl + struct).

Uses the legacy ``uinput_user_dev`` setup, available on every kernel the Pi runs.
Tests replace :class:`UInputDevice` with a fake that records events (see ``EventSink``).
"""

from __future__ import annotations

import fcntl
import os
import struct
from typing import Iterable, Protocol, Sequence

from .touch import (
    ABS_MT_POSITION_X,
    ABS_MT_POSITION_Y,
    ABS_MT_SLOT,
    ABS_MT_TRACKING_ID,
    ABS_X,
    ABS_Y,
    BTN_TOUCH,
    EV_ABS,
    EV_KEY,
    EV_SYN,
    INPUT_PROP_DIRECT,
    KEYBOARD_KEYS,
    MAX_TRACKING_ID,
    Event,
)

UI_DEV_CREATE = 0x5501
UI_DEV_DESTROY = 0x5502
UI_SET_EVBIT = 0x40045564
UI_SET_KEYBIT = 0x40045565
UI_SET_ABSBIT = 0x40045567
UI_SET_PROPBIT = 0x4004556E

ABS_CNT = 64
BUS_VIRTUAL = 0x06
_USER_DEV = struct.Struct("80sHHHHI" + "64i" * 4)
_EVENT = struct.Struct("@llHHi")  # struct input_event: timeval + type + code + value


class EventSink(Protocol):
    def emit(self, events: Sequence[Event]) -> None: ...

    def close(self) -> None: ...


class UInputDevice:
    def __init__(self, name: str, keys: Iterable[int] = (), abs_axes: dict | None = None,
                 props: Iterable[int] = (), path: str = "/dev/uinput", product: int = 1) -> None:
        self._fd = os.open(path, os.O_WRONLY | os.O_NONBLOCK)
        try:
            absmax = [0] * ABS_CNT
            absmin = [0] * ABS_CNT
            keys = list(keys)
            abs_axes = abs_axes or {}
            if keys:
                fcntl.ioctl(self._fd, UI_SET_EVBIT, EV_KEY)
                for key in keys:
                    fcntl.ioctl(self._fd, UI_SET_KEYBIT, key)
            if abs_axes:
                fcntl.ioctl(self._fd, UI_SET_EVBIT, EV_ABS)
                for axis, (lo, hi) in abs_axes.items():
                    fcntl.ioctl(self._fd, UI_SET_ABSBIT, axis)
                    absmin[axis], absmax[axis] = lo, hi
            fcntl.ioctl(self._fd, UI_SET_EVBIT, EV_SYN)
            for prop in props:
                fcntl.ioctl(self._fd, UI_SET_PROPBIT, prop)
            os.write(self._fd, _USER_DEV.pack(
                name.encode()[:79], BUS_VIRTUAL, 0x1209, product, 1, 0,
                *absmax, *absmin, *([0] * ABS_CNT), *([0] * ABS_CNT)))
            fcntl.ioctl(self._fd, UI_DEV_CREATE)
        except Exception:
            os.close(self._fd)
            raise

    def emit(self, events: Sequence[Event]) -> None:
        if events:
            os.write(self._fd, b"".join(_EVENT.pack(0, 0, t, c, v) for t, c, v in events))

    def close(self) -> None:
        if self._fd >= 0:
            try:
                fcntl.ioctl(self._fd, UI_DEV_DESTROY)
            finally:
                os.close(self._fd)
                self._fd = -1


def create_touchscreen(width: int, height: int, slots: int = 10) -> UInputDevice:
    return UInputDevice(
        "Treadmill companion touch",
        keys=[BTN_TOUCH],
        abs_axes={
            ABS_X: (0, width - 1),
            ABS_Y: (0, height - 1),
            ABS_MT_SLOT: (0, slots - 1),
            ABS_MT_TRACKING_ID: (0, MAX_TRACKING_ID),
            ABS_MT_POSITION_X: (0, width - 1),
            ABS_MT_POSITION_Y: (0, height - 1),
        },
        props=[INPUT_PROP_DIRECT],
        product=1,
    )


def create_keyboard() -> UInputDevice:
    return UInputDevice("Treadmill companion keys", keys=KEYBOARD_KEYS, product=2)
