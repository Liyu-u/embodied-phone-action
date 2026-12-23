"""Offline checks for the replay boundary. These do not require Isaac Sim."""
import math
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "simulation"))
from ka_replay import IDENTITY, TRACKS, Plan, angle, check
from analyze_run import relative


def x_rotation(degrees):
    half = math.radians(degrees / 2)
    return [math.cos(half), math.sin(half), 0, 0]


def example():
    frames = [dict(ns=i*20_000_000, **{track: x_rotation(a) for track in TRACKS})
              for i, a in enumerate([0, 15, 1, 2])]
    return dict(id="example", frames=frames, markers=dict(confirm=1, home=2, stop=3))


class TestReplay(unittest.TestCase):
    def test_confirm_is_not_home_or_end(self):
        item = example()
        self.assertAlmostEqual(angle(Plan(item, "output", "confirm").sample(1)), 15)
        self.assertAlmostEqual(angle(Plan(item, "output", "full").sample(.04)), 1)
        self.assertAlmostEqual(angle(Plan(item, "output", "full").sample(1)), 2)

    def test_short_arc_despite_sign(self):
        item = example()
        item["frames"][1]["raw"] = [-v for v in x_rotation(15)]
        self.assertAlmostEqual(angle(Plan(item, "raw", "full").sample(.01), x_rotation(7.5)), 0)

    def test_input_limit_is_checked_before_filtering_and_truncation(self):
        item = example()
        item["frames"][3]["raw"] = x_rotation(46)
        for mode in ("confirm", "full"):
            with self.assertRaisesRegex(ValueError, "ANGLE_LIMIT"):
                Plan(item, "output", mode)

    def test_stale_or_invalid(self):
        for t in (0, 200_000_000):
            item = example()
            item["frames"][1]["ns"] = t
            with self.assertRaises(ValueError):
                check(item)
        for v in (math.nan, True, 2):
            item = example()
            item["frames"][0]["output"][0] = v
            with self.assertRaises(ValueError):
                check(item)

    def test_no_implicit_confirm(self):
        item = example()
        del item["markers"]["confirm"]
        with self.assertRaisesRegex(ValueError, "NO_CONFIRM"):
            Plan(item, "filtered", "confirm")

    def test_tool_relative_axes(self):
        # Starting at +90 degrees around Z, rotate +15 around local X.
        u = math.sqrt(.5)
        a, b, _, _ = x_rotation(15)
        base = [u, 0, 0, u]
        self.assertAlmostEqual(angle(relative(base, [u*a,u*b,u*b,u*a]), x_rotation(15)), 0)
        self.assertAlmostEqual(angle(relative(base, base), IDENTITY), 0)
