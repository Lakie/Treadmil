"""Audio output routing on the Pi (ADR 0001, R14.3: one output at a time).

* ``console``: default sink is the virtual null sink ``companion_stream``; its monitor goes
  into the stream; the Pi's physical outputs stay silent.
* ``companion_bt``: default sink is the Bluetooth A2DP sink; the null sink (and so the
  audio track of the stream) is silent.

Works through ``pactl`` (pipewire-pulse on Bookworm, plain PulseAudio as well).
The command runner is injectable so tests never touch the real system.
"""

from __future__ import annotations

import subprocess
from typing import Callable, List, Optional, Sequence, Tuple

from .protocol import ROUTE_COMPANION_BT, ROUTE_CONSOLE

NULL_SINK = "companion_stream"
BT_SINK_PREFIXES = ("bluez_output.", "bluez_sink.")

Runner = Callable[[Sequence[str]], Tuple[int, str]]


def run_command(argv: Sequence[str]) -> Tuple[int, str]:
    try:
        proc = subprocess.run(list(argv), capture_output=True, text=True, timeout=5, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return 127, str(exc)
    return proc.returncode, proc.stdout


class RouteError(Exception):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


class AudioRouter:
    def __init__(self, runner: Runner = run_command, null_sink: str = NULL_SINK) -> None:
        self._run = runner
        self.null_sink = null_sink
        self.route = ROUTE_CONSOLE

    def _pactl(self, *args: str) -> str:
        rc, out = self._run(["pactl", *args])
        if rc != 0:
            raise RouteError("pactl_failed")
        return out

    def _sinks(self) -> List[str]:
        names = []
        for line in self._pactl("list", "short", "sinks").splitlines():
            cols = line.split("\t")
            if len(cols) >= 2:
                names.append(cols[1])
        return names

    def bt_sink(self) -> Optional[str]:
        try:
            sinks = self._sinks()
        except RouteError:
            return None
        return next((s for s in sinks if s.startswith(BT_SINK_PREFIXES)), None)

    def bt_available(self) -> bool:
        return self.bt_sink() is not None

    def _make_default(self, sink: str) -> None:
        self._pactl("set-default-sink", sink)
        for line in self._pactl("list", "short", "sink-inputs").splitlines():
            stream_id = line.split("\t", 1)[0].strip()
            if stream_id.isdigit():
                # A stream may vanish between list and move; that is fine.
                self._run(["pactl", "move-sink-input", stream_id, sink])

    def set_route(self, route: str) -> str:
        if route == ROUTE_CONSOLE:
            self._make_default(self.null_sink)
        elif route == ROUTE_COMPANION_BT:
            sink = self.bt_sink()
            if sink is None:
                raise RouteError("no_bt_sink")
            self._make_default(sink)
        else:
            raise RouteError("bad_route")
        self.route = route
        return route

    def reset_to_console(self) -> bool:
        """Back to silence on the Pi's own outputs. Returns True if it succeeded."""
        try:
            self.set_route(ROUTE_CONSOLE)
            return True
        except RouteError:
            self.route = ROUTE_CONSOLE
            return False

    def set_volume(self, level: int) -> None:
        if not 0 <= level <= 100:
            raise RouteError("bad_level")
        self._pactl("set-sink-volume", "@DEFAULT_SINK@", f"{level}%")

    def check_bt_lost(self) -> bool:
        """If BT is the route and its sink disappeared, fall back to console. True if changed."""
        if self.route == ROUTE_COMPANION_BT and self.bt_sink() is None:
            self.reset_to_console()
            return True
        return False
