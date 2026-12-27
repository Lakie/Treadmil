import asyncio
import json
import unittest

from companion_control.audio import AudioRouter
from companion_control.browser import Browser, BrowserError
from companion_control.server import ControlServer, ServerConfig
from companion_control.touch import ABS_MT_TRACKING_ID, BTN_TOUCH, EV_KEY


class FakeSink:
    def __init__(self):
        self.events = []

    def emit(self, events):
        self.events.extend(events)

    def close(self):
        pass


class FakeRouter(AudioRouter):
    def __init__(self, bt=False):
        super().__init__(runner=lambda argv: (0, ""))
        self.bt = bt
        self.history = []

    def bt_sink(self):
        return "bluez_output.X" if self.bt else None

    def _make_default(self, sink):
        self.history.append(sink)


class FakeBrowser(Browser):
    def __init__(self, fail=False):
        super().__init__("https://home/", http=lambda m, u: (0, ""))
        self.opened = []
        self.fail = fail

    def open(self, url):
        if self.fail:
            raise BrowserError("browser_unreachable")
        self.opened.append(url)


class ServerTest(unittest.IsolatedAsyncioTestCase):
    TOKEN = ""

    async def asyncSetUp(self):
        self.touch, self.keys = FakeSink(), FakeSink()
        self.router, self.browser = FakeRouter(), FakeBrowser()
        cfg = ServerConfig(host="127.0.0.1", port=0, heartbeat_timeout=0.3, bt_poll_interval=0.05,
                           token=self.TOKEN)
        self.server = ControlServer(cfg, self.touch, self.keys, self.router, self.browser)
        await self.server.start()

    async def asyncTearDown(self):
        await self.server.stop()

    async def connect(self, hello=True):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.server.port)
        if hello:
            await self.send(writer, {"t": "hello", "v": 1, "client": "test", "token": self.TOKEN})
            reply = await self.recv(reader)
            self.assertEqual(reply["t"], "hello")
        return reader, writer

    @staticmethod
    async def send(writer, obj):
        writer.write(json.dumps(obj).encode() + b"\n")
        await writer.drain()

    @staticmethod
    async def recv(reader, skip_state=True):
        while True:
            line = await asyncio.wait_for(reader.readline(), 2)
            if not line:
                return None
            msg = json.loads(line)
            if not (skip_state and msg.get("t") == "state"):
                return msg

    async def test_hello_reply_and_ping(self):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.server.port)
        await self.send(writer, {"t": "hello", "v": 1, "token": self.TOKEN})
        hello = await self.recv(reader)
        self.assertEqual(hello["screen"], {"w": 1280, "h": 720})
        self.assertEqual(hello["audio"], {"route": "console", "bt": False})
        await self.send(writer, {"t": "ping", "id": 42})
        self.assertEqual(await self.recv(reader), {"t": "pong", "id": 42})
        writer.close()

    async def test_hello_required_first(self):
        reader, writer = await self.connect(hello=False)
        await self.send(writer, {"t": "ping", "id": 1})
        self.assertEqual((await self.recv(reader))["code"], "hello_required")
        self.assertIsNone(await self.recv(reader))

    async def test_wrong_version_rejected(self):
        reader, writer = await self.connect(hello=False)
        await self.send(writer, {"t": "hello", "v": 2})
        self.assertEqual((await self.recv(reader))["code"], "unsupported_version")

    async def test_bad_line_reports_error_but_keeps_link(self):
        reader, writer = await self.connect()
        writer.write(b"garbage\n")
        self.assertEqual((await self.recv(reader))["code"], "bad_json")
        await self.send(writer, {"t": "nope", "id": 3})
        self.assertEqual(await self.recv(reader), {"t": "error", "code": "unknown_type", "detail": "nope", "id": 3})
        await self.send(writer, {"t": "ping", "id": 4})
        self.assertEqual((await self.recv(reader))["t"], "pong")
        writer.close()

    async def test_touch_goes_to_uinput(self):
        reader, writer = await self.connect()
        await self.send(writer, {"t": "touch", "p": [[0, 32768, 32768]]})
        await self.send(writer, {"t": "ping", "id": 1})
        await self.recv(reader)
        self.assertIn((EV_KEY, BTN_TOUCH, 1), self.touch.events)
        writer.close()

    async def test_audio_route_ack_and_nack(self):
        reader, writer = await self.connect()
        await self.send(writer, {"t": "audio.route", "id": 1, "route": "companion_bt"})
        self.assertEqual(await self.recv(reader),
                         {"t": "ack", "id": 1, "ok": False, "error": "no_bt_sink", "route": "console"})
        self.router.bt = True
        await self.send(writer, {"t": "audio.route", "id": 2, "route": "companion_bt"})
        self.assertEqual(await self.recv(reader), {"t": "ack", "id": 2, "ok": True, "route": "companion_bt"})
        writer.close()

    async def test_link_loss_releases_touch_and_returns_to_console(self):
        self.router.bt = True
        reader, writer = await self.connect()
        await self.send(writer, {"t": "audio.route", "id": 1, "route": "companion_bt"})
        await self.recv(reader)
        await self.send(writer, {"t": "touch", "p": [[1, 0, 0]]})
        # stop sending: heartbeat timeout closes the link
        self.assertIsNone(await self.recv(reader))
        await asyncio.sleep(0.05)
        self.assertEqual(self.router.route, "console")
        self.assertEqual(self.router.history[-1], "companion_stream")
        self.assertIn((3, ABS_MT_TRACKING_ID, -1), self.touch.events)
        self.assertEqual(self.touch.events[-2], (EV_KEY, BTN_TOUCH, 0))

    async def test_disconnect_returns_to_console(self):
        self.router.bt = True
        reader, writer = await self.connect()
        await self.send(writer, {"t": "audio.route", "id": 1, "route": "companion_bt"})
        await self.recv(reader)
        writer.close()
        await asyncio.sleep(0.1)
        self.assertEqual(self.router.route, "console")

    async def test_new_client_replaces_old(self):
        r1, w1 = await self.connect()
        r2, w2 = await self.connect()
        self.assertIsNone(await self.recv(r1))
        await self.send(w2, {"t": "ping", "id": 5})
        self.assertEqual((await self.recv(r2))["id"], 5)
        w2.close()

    async def test_bt_loss_is_pushed_as_state(self):
        self.router.bt = True
        reader, writer = await self.connect()
        await self.send(writer, {"t": "audio.route", "id": 1, "route": "companion_bt"})
        await self.recv(reader)
        self.router.bt = False
        deadline = asyncio.get_running_loop().time() + 1
        state = None
        while asyncio.get_running_loop().time() < deadline:
            await self.send(writer, {"t": "ping", "id": 0})
            msg = await self.recv(reader, skip_state=False)
            if msg["t"] == "state" and msg["audio"]["route"] == "console":
                state = msg
                break
        self.assertEqual(state, {"t": "state", "audio": {"route": "console", "bt": False}})
        writer.close()

    async def test_url_and_keys(self):
        reader, writer = await self.connect()
        await self.send(writer, {"t": "url", "id": 1, "url": "https://www.youtube.com/"})
        self.assertTrue((await self.recv(reader))["ok"])
        self.assertEqual(self.browser.opened, ["https://www.youtube.com/"])
        await self.send(writer, {"t": "key", "id": 2, "key": "home"})
        self.assertTrue((await self.recv(reader))["ok"])
        self.assertEqual(self.browser.opened[-1], "https://home/")
        await self.send(writer, {"t": "key", "id": 3, "key": "back"})
        self.assertTrue((await self.recv(reader))["ok"])
        self.assertTrue(self.keys.events)
        self.browser.fail = True
        await self.send(writer, {"t": "url", "id": 4, "url": "https://x/"})
        self.assertEqual(await self.recv(reader), {"t": "ack", "id": 4, "ok": False, "error": "browser_unreachable"})
        writer.close()

    async def test_too_long_line_closes(self):
        reader, writer = await self.connect()
        writer.write(b"{" + b" " * 9000 + b"}\n")
        await writer.drain()
        self.assertEqual((await self.recv(reader))["code"], "too_long")
        self.assertIsNone(await self.recv(reader))


    async def test_unauthenticated_peer_does_not_evict_the_console(self):
        r1, w1 = await self.connect()
        r2, w2 = await self.connect(hello=False)
        w2.write(b"garbage\n")
        await w2.drain()
        await self.recv(r2)  # bad_json, no takeover
        await self.send(w1, {"t": "ping", "id": 9})
        self.assertEqual(await self.recv(r1), {"t": "pong", "id": 9})
        w1.close()
        w2.close()

    async def test_error_detail_is_truncated(self):
        reader, writer = await self.connect()
        await self.send(writer, {"t": "x" * 1000, "id": 1})
        self.assertLessEqual(len((await self.recv(reader))["detail"]), 200)
        writer.close()


class TokenTest(ServerTest):
    TOKEN = "5ec2e7"

    async def test_wrong_or_missing_token_rejected_and_no_takeover(self):
        r1, w1 = await self.connect()
        for hello in ({"t": "hello", "v": 1, "token": "nope"}, {"t": "hello", "v": 1}):
            r2, w2 = await self.connect(hello=False)
            await self.send(w2, hello)
            self.assertEqual((await self.recv(r2))["code"], "bad_token")
            self.assertIsNone(await self.recv(r2))
        await self.send(w1, {"t": "ping", "id": 3})
        self.assertEqual(await self.recv(r1), {"t": "pong", "id": 3})
        w1.close()


if __name__ == "__main__":
    unittest.main()
