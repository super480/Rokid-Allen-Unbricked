"""The configured poses keep their protocol labels under the Landmarker."""
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "host"))
from gestures import SaltSprinkle, classify_pose


class GesturePoseTest(unittest.TestCase):
    def pose(self, extended, thumb=0):
        # Landmark positions in units of wrist-to-middle-MCP distance.
        points = [(0, 1, 0)] * 21
        for finger, (base, x) in zip(extended, [(5, -.30), (9, 0), (13, .28), (17, .53)]):
            points[base:base + 4] = ([(x, y, 0) for y in (0, -.28, -.55, -.8)] if finger
                                     else [(x, 0, 0), (x, -.22, 0), (x, -.14, .2), (x, .1, .2)])
        points[1:5] = ([(-.22, .82 - thumb * i * .27, 0) for i in range(4)] if thumb
                       else [(-.22, .65, 0), (-.37, .44, 0), (-.28, .28, .18), (-.20, .23, .25)])
        if thumb:
            points[1:5] = [(x - .67, y, z) for x, y, z in points[1:5]]
        return [SimpleNamespace(x=x, y=y, z=z) for x, y, z in points]

    def test_seven_existing_labels_and_unknown(self):
        cases = [
            ((1, 1, 1, 1), 0, "Open_Palm"),
            ((0, 0, 0, 0), 0, "Closed_Fist"),
            ((0, 0, 0, 0), 1, "Thumb_Up"),
            ((0, 0, 0, 0), -1, "Thumb_Down"),
            ((1, 0, 0, 0), 0, "Pointing_Up"),
            ((1, 1, 0, 0), 0, "Victory"),
            ((1, 0, 0, 1), 1, "ILoveYou"),
            ((0, 1, 1, 0), 0, "unknown"),
        ]
        for fingers, thumb, expected in cases:
            with self.subTest(expected=expected):
                points = self.pose(fingers, thumb)
                self.assertEqual(classify_pose(points, points, 640, 480), expected)

    def sprinkle_frame(self, fingers=3, dx=0, dy=0):
        world = self.pose((0, 0, 0, 0))
        world[4] = SimpleNamespace(x=-.28, y=.05, z=-.10)
        world[8] = SimpleNamespace(x=-.26, y=.05, z=-.10)
        world[12] = SimpleNamespace(x=-.25 if fingers == 3 else .32, y=.09, z=-.10)
        image = [SimpleNamespace(x=.5 + p.x * .17 + dx, y=.4 + p.y * .20 + dy) for p in world]
        return world, image

    def test_sprinkle_fires_in_all_four_directions_while_pinch_is_held(self):
        for dx, dy in ((.05, 0), (-.05, 0), (0, .05), (0, -.05)):
            with self.subTest(dx=dx, dy=dy):
                detector = SaltSprinkle()
                self.assertFalse(detector.update(*self.sprinkle_frame(), 640, 480, 0))
                self.assertTrue(detector.update(*self.sprinkle_frame(dx=dx, dy=dy), 640, 480, 120))
                self.assertFalse(detector.update(*self.sprinkle_frame(dx=2*dx, dy=2*dy), 640, 480, 210))

    def test_sprinkle_ignores_jitter_two_fingers_and_release(self):
        for fingers, dx in ((3, .005), (2, .08)):
            with self.subTest(fingers=fingers):
                detector = SaltSprinkle()
                self.assertFalse(detector.update(*self.sprinkle_frame(), 640, 480, 0))
                self.assertFalse(detector.update(*self.sprinkle_frame(fingers, dx=dx), 640, 480, 100))

    def test_sprinkle_ignores_movement_across_tracking_loss(self):
        detector = SaltSprinkle()
        self.assertFalse(detector.update(*self.sprinkle_frame(), 640, 480, 0))
        detector.update(None, None, 0, 0, 80)
        self.assertFalse(detector.update(*self.sprinkle_frame(dx=.06), 640, 480, 160))
        self.assertFalse(detector.update(*self.sprinkle_frame(dx=.15), 640, 480, 610))
