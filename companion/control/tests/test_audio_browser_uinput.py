import json
import struct
import unittest
from unittest import mock

from companion_control import uinput
from companion_control.audio import AudioRouter, RouteError
from companion_control.browser import Browser, BrowserError
from companion_control.touch import ABS_MT_POSITION_X, BTN_TOUCH, EV_ABS, EV_KEY, INPUT_PROP_DIRECT


class FakePactl:
    def __init__(self, sinks=("companion_stream",), inputs=(), fail=False):
        self.sinks = list(sinks)
        self.inputs = list(inputs)
        self.fail = fail
        self.calls = []

    def __call__(self, argv):
        self.calls.append(list(argv))
        if self.fail:
            return 1, ""
        if argv[1:] == ["list", "short", "sinks"]:
            return 0, "".join(f"{i}\t{s}\tPipeWire\ts16le 2ch 48000Hz\tIDLE\n" for i, s in enumerate(self.sinks))
        if argv[1:] == ["list", "short", "sink-inputs"]:
            return 0, "".join(f"{i}\t5\t-\tPipeWire\tfloat32le\n" for i in self.inputs)
        return 0, ""


class AudioRouterTest(unittest.TestCase):
    def test_console_sets_null_sink_and_moves_streams(self):
        fake = FakePactl(inputs=[41, 42])
        router = AudioRouter(fake)
        self.assertEqual(router.set_route("console"), "console")
        self.assertIn(["pactl", "set-default-sink", "companion_stream"], fake.calls)
        self.assertIn(["pactl", "move-sink-input", "41", "companion_stream"], fake.calls)
        self.assertIn(["pactl", "move-sink-input", "42", "companion_stream"], fake.calls)

    def test_bt_without_sink_is_refused_and_route_unchanged(self):
        router = AudioRouter(FakePactl())
        with self.assertRaises(RouteError) as ctx:
            router.set_route("companion_bt")
        self.assertEqual(ctx.exception.code, "no_bt_sink")
        self.assertEqual(router.route, "console")

    def test_bt_with_sink(self):
        fake = FakePactl(sinks=["companion_stream", "bluez_output.AA_BB.1"])
        router = AudioRouter(fake)
        router.set_route("companion_bt")
        self.assertEqual(router.route, "companion_bt")
        self.assertIn(["pactl", "set-default-sink", "bluez_output.AA_BB.1"], fake.calls)

    def test_bt_lost_falls_back_to_console(self):
        fake = FakePactl(sinks=["companion_stream", "bluez_sink.X.a2dp_sink"])
        router = AudioRouter(fake)
        router.set_route("companion_bt")
        self.assertFalse(router.check_bt_lost())
        fake.sinks = ["companion_stream"]
        self.assertTrue(router.check_bt_lost())
        self.assertEqual(router.route, "console")

    def test_reset_to_console_survives_pactl_failure(self):
        router = AudioRouter(FakePactl(fail=True))
        router.route = "companion_bt"
        self.assertFalse(router.reset_to_console())
        self.assertEqual(router.route, "console")
        self.assertFalse(router.bt_available())

    def test_volume(self):
        fake = FakePactl()
        AudioRouter(fake).set_volume(35)
        self.assertIn(["pactl", "set-sink-volume", "@DEFAULT_SINK@", "35%"], fake.calls)
        with self.assertRaises(RouteError):
            AudioRouter(fake).set_volume(-1)


class FakeHttp:
    def __init__(self, pages):
        self.pages = pages
        self.calls = []

    def __call__(self, method, url):
        self.calls.append((method, url))
        if url.endswith("/json/list"):
            return 200, json.dumps(self.pages)
        if "/json/new?" in url:
            return 200, json.dumps({"id": "NEW", "type": "page"})
        return 200, ""


class BrowserTest(unittest.TestCase):
    def test_open_creates_tab_and_closes_old_pages(self):
        http = FakeHttp([{"id": "A", "type": "page"}, {"id": "W", "type": "service_worker"}])
        Browser("https://home/", http=http).open("https://www.youtube.com/watch?v=x&t=1")
        self.assertEqual(http.calls[1], ("PUT", "http://127.0.0.1:9222/json/new?"
                                               "https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3Dx%26t%3D1"))
        self.assertEqual(http.calls[2], ("GET", "http://127.0.0.1:9222/json/close/A"))
        self.assertEqual(len(http.calls), 3)  # service worker untouched

    def test_home(self):
        http = FakeHttp([])
        Browser("https://www.youtube.com/", port=9333, http=http).home()
        self.assertTrue(http.calls[1][1].startswith("http://127.0.0.1:9333/json/new?https%3A"))

    def test_unreachable(self):
        with self.assertRaises(BrowserError) as ctx:
            Browser("x", http=lambda m, u: (0, "")).open("https://a/")
        self.assertEqual(ctx.exception.code, "browser_unreachable")


class UInputTest(unittest.TestCase):
    def test_struct_sizes(self):
        self.assertEqual(uinput._USER_DEV.size, 80 + 8 + 4 + 4 * 64 * 4)
        self.assertEqual(uinput._EVENT.size, struct.calcsize("@llHHi"))

    def test_touchscreen_setup_and_emit(self):
        with mock.patch.object(uinput.os, "open", return_value=99), \
                mock.patch.object(uinput.os, "write") as write, \
                mock.patch.object(uinput.os, "close") as close, \
                mock.patch.object(uinput.fcntl, "ioctl") as ioctl:
            dev = uinput.create_touchscreen(1280, 720)
            ioctls = [c.args[1:] for c in ioctl.call_args_list]
            self.assertIn((uinput.UI_SET_EVBIT, EV_KEY), ioctls)
            self.assertIn((uinput.UI_SET_KEYBIT, BTN_TOUCH), ioctls)
            self.assertIn((uinput.UI_SET_ABSBIT, ABS_MT_POSITION_X), ioctls)
            self.assertIn((uinput.UI_SET_PROPBIT, INPUT_PROP_DIRECT), ioctls)
            self.assertEqual(ioctls[-1], (uinput.UI_DEV_CREATE,))
            setup = uinput._USER_DEV.unpack(write.call_args_list[0].args[1])
            absmax = setup[6:6 + 64]
            self.assertEqual(absmax[ABS_MT_POSITION_X], 1279)
            self.assertTrue(setup[0].startswith(b"Treadmill companion touch"))

            dev.emit([(EV_ABS, ABS_MT_POSITION_X, 5), (0, 0, 0)])
            payload = write.call_args_list[-1].args[1]
            self.assertEqual(len(payload), 2 * uinput._EVENT.size)
            self.assertEqual(uinput._EVENT.unpack(payload[:uinput._EVENT.size])[2:], (EV_ABS, ABS_MT_POSITION_X, 5))

            dev.close()
            self.assertEqual(ioctl.call_args_list[-1].args[1:], (uinput.UI_DEV_DESTROY,))
            close.assert_called_once_with(99)

    def test_setup_failure_closes_fd(self):
        with mock.patch.object(uinput.os, "open", return_value=7), \
                mock.patch.object(uinput.os, "close") as close, \
                mock.patch.object(uinput.fcntl, "ioctl", side_effect=OSError("nope")):
            with self.assertRaises(OSError):
                uinput.create_keyboard()
            close.assert_called_once_with(7)


if __name__ == "__main__":
    unittest.main()
