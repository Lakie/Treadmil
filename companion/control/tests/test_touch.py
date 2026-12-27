import unittest

from companion_control.protocol import NORM_MAX, Pointer
from companion_control.touch import (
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
    KEY_F5,
    KEY_LEFT,
    KEY_LEFTALT,
    SYN_REPORT,
    TouchMapper,
    key_events,
    scale,
)

SYN = (EV_SYN, SYN_REPORT, 0)


class ScaleTest(unittest.TestCase):
    def test_ends_map_to_ends(self):
        self.assertEqual(scale(0, 1280), 0)
        self.assertEqual(scale(NORM_MAX, 1280), 1279)
        self.assertEqual(scale(NORM_MAX, 720), 719)

    def test_middle(self):
        self.assertEqual(scale(NORM_MAX // 2, 1281), 640)

    def test_degenerate(self):
        self.assertEqual(scale(NORM_MAX, 1), 0)


class TouchMapperTest(unittest.TestCase):
    def setUp(self):
        self.m = TouchMapper(1280, 720, slots=2)

    def test_single_tap(self):
        down = self.m.apply([Pointer(0, NORM_MAX, 0)])
        self.assertEqual(down, [
            (EV_ABS, ABS_MT_SLOT, 0), (EV_ABS, ABS_MT_TRACKING_ID, 0),
            (EV_ABS, ABS_MT_POSITION_X, 1279), (EV_ABS, ABS_MT_POSITION_Y, 0),
            (EV_KEY, BTN_TOUCH, 1), (EV_ABS, ABS_X, 1279), (EV_ABS, ABS_Y, 0), SYN,
        ])
        up = self.m.apply([])
        self.assertEqual(up, [
            (EV_ABS, ABS_MT_SLOT, 0), (EV_ABS, ABS_MT_TRACKING_ID, -1), (EV_KEY, BTN_TOUCH, 0), SYN,
        ])

    def test_repeat_frame_emits_nothing(self):
        self.m.apply([Pointer(0, 100, 100)])
        self.assertEqual(self.m.apply([Pointer(0, 100, 100)]), [])
        self.assertEqual(self.m.apply([]) [-1], SYN)
        self.assertEqual(self.m.apply([]), [])

    def test_move_only_changed_axis(self):
        self.m.apply([Pointer(0, 0, 0)])
        events = self.m.apply([Pointer(0, 0, NORM_MAX)])
        self.assertEqual(events, [
            (EV_ABS, ABS_MT_SLOT, 0), (EV_ABS, ABS_MT_POSITION_Y, 719), (EV_ABS, ABS_Y, 719), SYN,
        ])

    def test_two_fingers_get_two_slots_and_new_tracking_ids(self):
        self.m.apply([Pointer(5, 0, 0)])
        events = self.m.apply([Pointer(5, 0, 0), Pointer(9, NORM_MAX, NORM_MAX)])
        self.assertIn((EV_ABS, ABS_MT_SLOT, 1), events)
        self.assertIn((EV_ABS, ABS_MT_TRACKING_ID, 1), events)
        self.assertNotIn((EV_KEY, BTN_TOUCH, 1), events)  # already touching
        self.assertEqual(self.m.active_slots, {5: 0, 9: 1})

    def test_first_finger_up_second_stays(self):
        self.m.apply([Pointer(1, 0, 0), Pointer(2, NORM_MAX, NORM_MAX)])
        events = self.m.apply([Pointer(2, NORM_MAX, NORM_MAX)])
        self.assertEqual(events[:2], [(EV_ABS, ABS_MT_SLOT, 0), (EV_ABS, ABS_MT_TRACKING_ID, -1)])
        self.assertNotIn((EV_KEY, BTN_TOUCH, 0), events)
        # primary (single-touch emulation) moves to the remaining finger
        self.assertIn((EV_ABS, ABS_X, 1279), events)
        self.assertEqual(self.m.active_slots, {2: 1})

    def test_freed_slot_is_reused(self):
        self.m.apply([Pointer(1, 0, 0), Pointer(2, 0, 0)])
        self.m.apply([Pointer(2, 0, 0)])
        events = self.m.apply([Pointer(2, 0, 0), Pointer(3, 10, 10)])
        self.assertIn((EV_ABS, ABS_MT_SLOT, 0), events)
        self.assertEqual(self.m.active_slots, {2: 1, 3: 0})

    def test_extra_fingers_ignored(self):
        events = self.m.apply([Pointer(1, 0, 0), Pointer(2, 0, 0), Pointer(3, 0, 0)])
        tracking = [e for e in events if e[1] == ABS_MT_TRACKING_ID]
        self.assertEqual(len(tracking), 2)
        self.assertEqual(set(self.m.active_slots), {1, 2})

    def test_release_all(self):
        self.m.apply([Pointer(1, 0, 0), Pointer(2, 0, 0)])
        events = self.m.release_all()
        self.assertEqual([e for e in events if e[1] == ABS_MT_TRACKING_ID],
                         [(EV_ABS, ABS_MT_TRACKING_ID, -1)] * 2)
        self.assertIn((EV_KEY, BTN_TOUCH, 0), events)
        self.assertEqual(self.m.release_all(), [])

    def test_tracking_id_wraps(self):
        m = TouchMapper(10, 10, slots=1)
        m._next_tracking_id = 65535
        self.assertIn((EV_ABS, ABS_MT_TRACKING_ID, 65535), m.apply([Pointer(0, 0, 0)]))
        m.apply([])
        self.assertIn((EV_ABS, ABS_MT_TRACKING_ID, 0), m.apply([Pointer(0, 0, 0)]))

    def test_invalid_size(self):
        with self.assertRaises(ValueError):
            TouchMapper(0, 720)


class KeyEventsTest(unittest.TestCase):
    def test_back_is_alt_left(self):
        events = key_events("back")
        presses = [e for e in events if e[0] == EV_KEY]
        self.assertEqual(presses, [(EV_KEY, KEY_LEFTALT, 1), (EV_KEY, KEY_LEFT, 1),
                                   (EV_KEY, KEY_LEFT, 0), (EV_KEY, KEY_LEFTALT, 0)])
        self.assertEqual(events[-1], SYN)

    def test_reload(self):
        self.assertEqual([e for e in key_events("reload") if e[0] == EV_KEY],
                         [(EV_KEY, KEY_F5, 1), (EV_KEY, KEY_F5, 0)])

    def test_home_is_not_a_key(self):
        with self.assertRaises(ValueError):
            key_events("home")


if __name__ == "__main__":
    unittest.main()
