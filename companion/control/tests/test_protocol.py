import json
import unittest

from companion_control import protocol as p


class ParseTest(unittest.TestCase):
    def test_hello(self):
        msg = p.parse_line(b'{"t":"hello","v":1,"client":"r804"}')
        self.assertEqual(msg, p.Hello(1, "r804"))

    def test_hello_token(self):
        self.assertEqual(p.parse_line('{"t":"hello","v":1,"token":"ab"}'), p.Hello(1, "", "ab"))
        with self.assertRaises(p.ProtocolError):
            p.parse_line('{"t":"hello","v":1,"token":5}')

    def test_hello_without_client(self):
        self.assertEqual(p.parse_line('{"t":"hello","v":1}'), p.Hello(1, ""))

    def test_ping(self):
        self.assertEqual(p.parse_line('{"t":"ping","id":7}'), p.Ping(7))

    def test_touch_full_set(self):
        msg = p.parse_line('{"t":"touch","p":[[0,0,65535],[3,100,200]]}')
        self.assertEqual(msg, p.Touch((p.Pointer(0, 0, 65535), p.Pointer(3, 100, 200))))

    def test_touch_empty_means_all_up(self):
        self.assertEqual(p.parse_line('{"t":"touch","p":[]}'), p.Touch(()))

    def test_touch_rejects_out_of_range(self):
        with self.assertRaises(p.ProtocolError) as ctx:
            p.parse_line('{"t":"touch","p":[[0,65536,0]]}')
        self.assertEqual(ctx.exception.code, "bad_field")

    def test_touch_rejects_duplicates_and_shape(self):
        for line in ('{"t":"touch","p":[[0,1,1],[0,2,2]]}',
                     '{"t":"touch","p":[[0,1]]}',
                     '{"t":"touch","p":[[0,1.5,1]]}',
                     '{"t":"touch","p":[[true,1,1]]}',
                     '{"t":"touch","p":{}}',
                     '{"t":"touch"}'):
            with self.subTest(line=line), self.assertRaises(p.ProtocolError):
                p.parse_line(line)

    def test_touch_too_many_pointers(self):
        pts = [[i, 0, 0] for i in range(p.MAX_POINTERS + 1)]
        with self.assertRaises(p.ProtocolError):
            p.parse_line(json.dumps({"t": "touch", "p": pts}))

    def test_audio_route(self):
        self.assertEqual(p.parse_line('{"t":"audio.route","id":1,"route":"companion_bt"}'),
                         p.AudioRoute(1, "companion_bt"))
        with self.assertRaises(p.ProtocolError) as ctx:
            p.parse_line('{"t":"audio.route","id":4,"route":"hdmi"}')
        self.assertEqual(ctx.exception.msg_id, 4)

    def test_volume_bounds(self):
        self.assertEqual(p.parse_line('{"t":"audio.volume","id":2,"level":100}'), p.AudioVolume(2, 100))
        with self.assertRaises(p.ProtocolError):
            p.parse_line('{"t":"audio.volume","id":2,"level":101}')

    def test_url_only_http(self):
        self.assertEqual(p.parse_line('{"t":"url","id":3,"url":"https://www.youtube.com/"}'),
                         p.OpenUrl(3, "https://www.youtube.com/"))
        for url in ("file:///etc/passwd", "javascript:alert(1)", "chrome://settings", "https://a b"):
            with self.subTest(url=url), self.assertRaises(p.ProtocolError):
                p.parse_line(json.dumps({"t": "url", "id": 3, "url": url}))

    def test_key(self):
        self.assertEqual(p.parse_line('{"t":"key","id":5,"key":"back"}'), p.Key(5, "back"))
        with self.assertRaises(p.ProtocolError):
            p.parse_line('{"t":"key","id":5,"key":"power"}')

    def test_unknown_type_keeps_id(self):
        with self.assertRaises(p.ProtocolError) as ctx:
            p.parse_line('{"t":"future.thing","id":9}')
        self.assertEqual((ctx.exception.code, ctx.exception.msg_id), ("unknown_type", 9))

    def test_unknown_fields_ignored(self):
        self.assertEqual(p.parse_line('{"t":"ping","id":1,"extra":{"x":1}}'), p.Ping(1))

    def test_bad_json(self):
        for line in (b"not json", b"[1,2]", b'{"v":1}', b"\xff\xfe", b'{"t":1}'):
            with self.subTest(line=line), self.assertRaises(p.ProtocolError):
                p.parse_line(line)

    def test_too_long(self):
        with self.assertRaises(p.ProtocolError) as ctx:
            p.parse_line(b"{" + b" " * p.MAX_LINE_BYTES + b"}")
        self.assertEqual(ctx.exception.code, "too_long")

    def test_bool_is_not_int(self):
        with self.assertRaises(p.ProtocolError):
            p.parse_line('{"t":"ping","id":true}')


class EncodeTest(unittest.TestCase):
    def test_encode_is_one_compact_line(self):
        data = p.encode(p.ack(3, route="console"))
        self.assertTrue(data.endswith(b"\n"))
        self.assertEqual(data.count(b"\n"), 1)
        self.assertEqual(json.loads(data), {"t": "ack", "id": 3, "ok": True, "route": "console"})

    def test_hello_reply(self):
        msg = p.hello_reply("srv", 1280, 720, 5600, "opus", "console", False)
        self.assertEqual(msg["v"], p.PROTOCOL_VERSION)
        self.assertEqual(msg["screen"], {"w": 1280, "h": 720})
        self.assertEqual(msg["stream"]["container"], "mpegts")

    def test_error_and_nack(self):
        self.assertEqual(p.error("bad_json"), {"t": "error", "code": "bad_json"})
        self.assertEqual(p.ack(1, False, "no_bt_sink"), {"t": "ack", "id": 1, "ok": False, "error": "no_bt_sink"})


if __name__ == "__main__":
    unittest.main()
