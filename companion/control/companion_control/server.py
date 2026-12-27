"""asyncio TCP server for the control channel (one active client: the console R804).

Safety rules (ADR 0001, R14.3):
* link lost (no line for ``heartbeat_timeout`` s, disconnect, or another client took over)
  -> all fingers lifted, audio route back to ``console`` (silence on the Pi's outputs);
* the R804 enables its AudioTrack only after an ``ack`` for ``audio.route``.
"""

from __future__ import annotations

import asyncio
import hmac
import logging
import socket
from dataclasses import dataclass
from typing import Optional

from . import protocol as p
from .audio import AudioRouter, RouteError
from .browser import Browser, BrowserError
from .touch import TouchMapper, key_events
from .uinput import EventSink

log = logging.getLogger("companion.control")


@dataclass
class ServerConfig:
    host: str = "0.0.0.0"
    port: int = 5601
    width: int = 1280
    height: int = 720
    stream_port: int = 5600
    audio_codec: str = "opus"
    heartbeat_timeout: float = 2.0
    bt_poll_interval: float = 2.0
    server_name: str = "treadmill-companion/1"
    # Pairing token (COMPANION_TOKEN); empty = no check (tests, first bring-up only).
    token: str = ""


class ControlServer:
    def __init__(self, config: ServerConfig, touch: EventSink, keys: EventSink,
                 router: AudioRouter, browser: Browser) -> None:
        self.config = config
        self._touch = touch
        self._keys = keys
        self._router = router
        self._browser = browser
        self._mapper = TouchMapper(config.width, config.height)
        self._active: Optional[asyncio.StreamWriter] = None
        self._server: Optional[asyncio.AbstractServer] = None
        self._bt_task: Optional[asyncio.Task] = None
        self._last_bt: Optional[bool] = None

    # ---- lifecycle -------------------------------------------------------------------------

    async def start(self) -> None:
        await asyncio.to_thread(self._router.reset_to_console)
        self._server = await asyncio.start_server(
            self._handle, sock=self._listen_socket(), limit=p.MAX_LINE_BYTES + 2)
        self._bt_task = asyncio.create_task(self._bt_watch())

    def _listen_socket(self) -> socket.socket:
        """IP_FREEBIND: listen on the direct-link address even before the cable is plugged in."""
        family = socket.AF_INET6 if ":" in self.config.host else socket.AF_INET
        sock = socket.socket(family, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "IP_FREEBIND") and family == socket.AF_INET:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_FREEBIND, 1)
        sock.bind((self.config.host, self.config.port))
        sock.listen(4)
        sock.setblocking(False)
        return sock

    @property
    def port(self) -> int:
        assert self._server is not None
        return self._server.sockets[0].getsockname()[1]

    async def stop(self) -> None:
        if self._bt_task:
            self._bt_task.cancel()
        if self._server:
            self._server.close()
            await self._server.wait_closed()
        if self._active:
            self._active.close()
        self._release_touches()
        await asyncio.to_thread(self._router.reset_to_console)

    async def serve_forever(self) -> None:
        await self.start()
        assert self._server is not None
        async with self._server:
            await self._server.serve_forever()

    # ---- helpers ---------------------------------------------------------------------------

    def _release_touches(self) -> None:
        try:
            self._touch.emit(self._mapper.release_all())
        except OSError:
            log.exception("uinput write failed")

    async def _link_lost(self) -> None:
        self._release_touches()
        await asyncio.to_thread(self._router.reset_to_console)

    @staticmethod
    async def _send(writer: asyncio.StreamWriter, msg: dict) -> None:
        writer.write(p.encode(msg))
        await writer.drain()

    async def _push_state(self) -> None:
        if self._active is not None:
            try:
                await self._send(self._active, p.state(self._router.route, bool(self._last_bt)))
            except (ConnectionError, RuntimeError):
                pass

    async def _bt_watch(self) -> None:
        while True:
            await asyncio.sleep(self.config.bt_poll_interval)
            changed = await asyncio.to_thread(self._router.check_bt_lost)
            bt = await asyncio.to_thread(self._router.bt_available)
            if changed or bt != self._last_bt:
                self._last_bt = bt
                await self._push_state()

    # ---- connection ------------------------------------------------------------------------

    def _take_over(self, writer: asyncio.StreamWriter) -> None:
        """Called only after a valid hello: an unauthenticated peer cannot kick the console off."""
        previous, self._active = self._active, writer
        if previous is not None and previous is not writer:
            log.info("new client %s replaces the previous one", writer.get_extra_info("peername"))
            previous.close()
            self._release_touches()

    async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        peer = writer.get_extra_info("peername")
        log.info("client connected: %s", peer)
        try:
            await self._session(reader, writer)
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            if self._active is writer:
                self._active = None
                log.info("link lost: %s -> touches released, audio route console", peer)
                await self._link_lost()
            writer.close()

    async def _readline(self, reader: asyncio.StreamReader) -> Optional[bytes]:
        try:
            line = await asyncio.wait_for(reader.readline(), self.config.heartbeat_timeout)
        except asyncio.TimeoutError:
            return None
        except (ValueError, asyncio.LimitOverrunError) as exc:
            raise p.ProtocolError("too_long") from exc
        return line if line else None

    async def _session(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        hello_done = False
        while not hello_done or self._active is writer:
            try:
                line = await self._readline(reader)
                if line is None:
                    return  # timeout or EOF
                if not line.strip():
                    continue
                msg = p.parse_line(line.rstrip(b"\r\n"))
            except p.ProtocolError as exc:
                await self._send(writer, p.error(exc.code, exc.detail, exc.msg_id))
                if exc.code == "too_long":
                    return
                continue
            if not hello_done:
                if not isinstance(msg, p.Hello):
                    await self._send(writer, p.error("hello_required"))
                    return
                if msg.version != p.PROTOCOL_VERSION:
                    await self._send(writer, p.error("unsupported_version", str(p.PROTOCOL_VERSION)))
                    return
                if self.config.token and not hmac.compare_digest(
                        msg.token.encode("utf-8"), self.config.token.encode("utf-8")):
                    log.warning("hello with a wrong pairing token from %s", writer.get_extra_info("peername"))
                    await self._send(writer, p.error("bad_token"))
                    return
                hello_done = True
                self._take_over(writer)
                self._last_bt = await asyncio.to_thread(self._router.bt_available)
                c = self.config
                await self._send(writer, p.hello_reply(
                    c.server_name, c.width, c.height, c.stream_port, c.audio_codec,
                    self._router.route, self._last_bt))
                continue
            await self._dispatch(msg, writer)

    async def _dispatch(self, msg: p.Message, writer: asyncio.StreamWriter) -> None:
        if isinstance(msg, p.Ping):
            await self._send(writer, p.pong(msg.id))
        elif isinstance(msg, p.Touch):
            try:
                self._touch.emit(self._mapper.apply(msg.pointers))
            except OSError:
                log.exception("uinput write failed")
        elif isinstance(msg, p.AudioRoute):
            try:
                route = await asyncio.to_thread(self._router.set_route, msg.route)
                await self._send(writer, p.ack(msg.id, route=route))
            except RouteError as exc:
                await self._send(writer, p.ack(msg.id, False, exc.code, route=self._router.route))
        elif isinstance(msg, p.AudioVolume):
            try:
                await asyncio.to_thread(self._router.set_volume, msg.level)
                await self._send(writer, p.ack(msg.id))
            except RouteError as exc:
                await self._send(writer, p.ack(msg.id, False, exc.code))
        elif isinstance(msg, p.OpenUrl):
            try:
                await asyncio.to_thread(self._browser.open, msg.url)
                await self._send(writer, p.ack(msg.id))
            except BrowserError as exc:
                await self._send(writer, p.ack(msg.id, False, exc.code))
        elif isinstance(msg, p.Key):
            try:
                if msg.key == "home":
                    await asyncio.to_thread(self._browser.home)
                else:
                    self._keys.emit(key_events(msg.key))
                await self._send(writer, p.ack(msg.id))
            except BrowserError as exc:
                await self._send(writer, p.ack(msg.id, False, exc.code))
            except OSError:
                await self._send(writer, p.ack(msg.id, False, "uinput_failed"))
        elif isinstance(msg, p.Hello):
            await self._send(writer, p.error("hello_repeated"))
