"""Control protocol v1: one JSON object per line (see companion/PROTOCOL.md).

Pure parsing/encoding, no I/O. Everything here is covered by tests/test_protocol.py.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Optional, Union

PROTOCOL_VERSION = 1
MAX_LINE_BYTES = 4096
NORM_MAX = 65535  # touch coordinates are normalised to 0..NORM_MAX on both axes
MAX_POINTERS = 10

ROUTE_CONSOLE = "console"
ROUTE_COMPANION_BT = "companion_bt"
AUDIO_ROUTES = (ROUTE_CONSOLE, ROUTE_COMPANION_BT)

KEYS = ("back", "forward", "reload", "home")
URL_SCHEMES = ("http://", "https://")


class ProtocolError(Exception):
    """A line that cannot be accepted. ``code`` goes back to the client in an ``error`` message."""

    def __init__(self, code: str, detail: str = "", msg_id: Optional[int] = None) -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail
        self.msg_id = msg_id


@dataclass(frozen=True)
class Hello:
    version: int
    client: str
    token: str = ""


@dataclass(frozen=True)
class Ping:
    id: int


@dataclass(frozen=True)
class Pointer:
    id: int
    x: int  # 0..NORM_MAX
    y: int  # 0..NORM_MAX


@dataclass(frozen=True)
class Touch:
    """Full set of pointers that are down right now. Empty tuple = all fingers lifted."""

    pointers: tuple = field(default_factory=tuple)


@dataclass(frozen=True)
class AudioRoute:
    id: int
    route: str


@dataclass(frozen=True)
class AudioVolume:
    id: int
    level: int  # 0..100


@dataclass(frozen=True)
class OpenUrl:
    id: int
    url: str


@dataclass(frozen=True)
class Key:
    id: int
    key: str


Message = Union[Hello, Ping, Touch, AudioRoute, AudioVolume, OpenUrl, Key]


def _int(obj: dict, name: str, lo: int, hi: int, msg_id: Optional[int] = None) -> int:
    value = obj.get(name)
    # bool is a subclass of int in Python; reject it explicitly.
    if not isinstance(value, int) or isinstance(value, bool):
        raise ProtocolError("bad_field", f"{name} must be an integer", msg_id)
    if value < lo or value > hi:
        raise ProtocolError("bad_field", f"{name} out of range {lo}..{hi}", msg_id)
    return value


def _str(obj: dict, name: str, msg_id: Optional[int] = None) -> str:
    value = obj.get(name)
    if not isinstance(value, str):
        raise ProtocolError("bad_field", f"{name} must be a string", msg_id)
    return value


def _parse_pointers(raw: Any) -> tuple:
    if not isinstance(raw, list):
        raise ProtocolError("bad_field", "p must be an array")
    if len(raw) > MAX_POINTERS:
        raise ProtocolError("bad_field", f"at most {MAX_POINTERS} pointers")
    pointers = []
    seen = set()
    for item in raw:
        if (
            not isinstance(item, list)
            or len(item) != 3
            or not all(isinstance(v, int) and not isinstance(v, bool) for v in item)
        ):
            raise ProtocolError("bad_field", "pointer must be [id, x, y] integers")
        pid, x, y = item
        if not 0 <= pid <= 255:
            raise ProtocolError("bad_field", "pointer id out of range 0..255")
        if pid in seen:
            raise ProtocolError("bad_field", "duplicate pointer id")
        seen.add(pid)
        if not (0 <= x <= NORM_MAX and 0 <= y <= NORM_MAX):
            raise ProtocolError("bad_field", f"pointer coordinates out of range 0..{NORM_MAX}")
        pointers.append(Pointer(pid, x, y))
    return tuple(pointers)


def parse_line(line: Union[bytes, str]) -> Message:
    """Parse one line (without or with the trailing newline)."""
    if isinstance(line, bytes):
        if len(line) > MAX_LINE_BYTES:
            raise ProtocolError("too_long")
        try:
            line = line.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ProtocolError("bad_json", "not UTF-8") from exc
    elif len(line.encode("utf-8")) > MAX_LINE_BYTES:
        raise ProtocolError("too_long")
    try:
        obj = json.loads(line)
    except ValueError as exc:
        raise ProtocolError("bad_json", str(exc)) from exc
    if not isinstance(obj, dict):
        raise ProtocolError("bad_json", "line must be a JSON object")
    kind = obj.get("t")
    if not isinstance(kind, str):
        raise ProtocolError("bad_field", "t must be a string")

    raw_id = obj.get("id")
    msg_id = raw_id if isinstance(raw_id, int) and not isinstance(raw_id, bool) else None

    if kind == "hello":
        version = _int(obj, "v", 0, 2**31 - 1)
        client = obj.get("client", "")
        if not isinstance(client, str):
            raise ProtocolError("bad_field", "client must be a string")
        token = obj.get("token", "")
        if not isinstance(token, str):
            raise ProtocolError("bad_field", "token must be a string")
        return Hello(version, client[:128], token[:256])
    if kind == "ping":
        return Ping(_int(obj, "id", 0, 2**53))
    if kind == "touch":
        return Touch(_parse_pointers(obj.get("p")))
    if kind == "audio.route":
        mid = _int(obj, "id", 0, 2**53)
        route = _str(obj, "route", mid)
        if route not in AUDIO_ROUTES:
            raise ProtocolError("bad_field", f"route must be one of {AUDIO_ROUTES}", mid)
        return AudioRoute(mid, route)
    if kind == "audio.volume":
        mid = _int(obj, "id", 0, 2**53)
        return AudioVolume(mid, _int(obj, "level", 0, 100, mid))
    if kind == "url":
        mid = _int(obj, "id", 0, 2**53)
        url = _str(obj, "url", mid)
        if not url.startswith(URL_SCHEMES) or len(url) > 2048 or any(c in url for c in "\r\n\t "):
            raise ProtocolError("bad_field", "url must be http(s), no whitespace, <= 2048 chars", mid)
        return OpenUrl(mid, url)
    if kind == "key":
        mid = _int(obj, "id", 0, 2**53)
        key = _str(obj, "key", mid)
        if key not in KEYS:
            raise ProtocolError("bad_field", f"key must be one of {KEYS}", mid)
        return Key(mid, key)
    raise ProtocolError("unknown_type", kind, msg_id)


def encode(obj: dict) -> bytes:
    """Encode a server message as one compact UTF-8 line with a trailing newline."""
    data = json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    if len(data) >= MAX_LINE_BYTES:
        raise ValueError("message too long")
    return data + b"\n"


def hello_reply(server: str, width: int, height: int, stream_port: int, audio_codec: str,
                route: str, bt_available: bool) -> dict:
    return {
        "t": "hello",
        "v": PROTOCOL_VERSION,
        "server": server,
        "screen": {"w": width, "h": height},
        "stream": {"port": stream_port, "container": "mpegts", "video": "h264", "audio": audio_codec},
        "audio": {"route": route, "bt": bt_available},
    }


def pong(msg_id: int) -> dict:
    return {"t": "pong", "id": msg_id}


def ack(msg_id: int, ok: bool = True, error: Optional[str] = None, **extra: Any) -> dict:
    out: dict = {"t": "ack", "id": msg_id, "ok": ok}
    if error is not None:
        out["error"] = error
    out.update(extra)
    return out


MAX_DETAIL = 200


def error(code: str, detail: str = "", msg_id: Optional[int] = None) -> dict:
    out: dict = {"t": "error", "code": code}
    if detail:
        out["detail"] = detail[:MAX_DETAIL]  # never echo a whole hostile line back
    if msg_id is not None:
        out["id"] = msg_id
    return out


def state(route: str, bt_available: bool) -> dict:
    return {"t": "state", "audio": {"route": route, "bt": bt_available}}
