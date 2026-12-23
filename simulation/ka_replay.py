"""Simulation-only trajectory semantics shared by preflight and the Isaac Sim process."""

from bisect import bisect_left
import math
import re

IDENTITY = (1, 0, 0, 0)
TRACKS = ("raw", "filtered", "output")
MAX_ANGLE_DEG = 45


def normalized(q):
    if len(q) != 4 or any(type(v) not in (int, float) for v in q):
        raise ValueError("Invalid wxyz components")
    n = math.hypot(*q)
    if not 0.9999 < n < 1.0001:
        raise ValueError("Expected a finite, unit wxyz quaternion")
    return [x / n for x in q]


def angle(a, b=IDENTITY):
    a, b = normalized(a), normalized(b)
    chord = min(math.dist(a, b), math.dist(a, [-x for x in b]))
    return math.degrees(4 * math.asin(chord / 2))


def check(case):
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,96}", case["id"]):
        raise ValueError("Invalid session ID")
    frames = case["frames"]
    if len(frames) < 2 or frames[0]["ns"] != 0 or case["markers"]["stop"] != len(frames)-1:
        raise ValueError("Missing calibration, samples or stop")
    for name, index in case["markers"].items():
        if name not in ("confirm", "home", "stop") or type(index) is not int or not 0 < index < len(frames):
            raise ValueError("Invalid marker")
    for i, frame in enumerate(frames):
        if type(frame["ns"]) is not int or (i and not 0 < frame["ns"] - frames[i-1]["ns"] < 200_000_000):
            raise ValueError("Non-monotonic or stale sensor sample")
        for track in TRACKS:
            q = normalized(frame[track])
            if i == 0 and angle(q) > 0.001:
                raise ValueError("Invalid zero pose")


def stats(case):
    frames = case["frames"]
    angles = {track: [angle(r[track]) for r in frames] for track in TRACKS}
    peaks = {k: max(values) for k, values in angles.items()}
    return dict(id=case["id"], origin=case["origin"], samples=len(frames)-1,
                duration_s=frames[-1]["ns"] / 1e9, markers=case["markers"],
                peak_deg=peaks, over45={k: sum(v > MAX_ANGLE_DEG for v in values)
                                       for k, values in angles.items()},
                eligible=max(peaks.values()) <= MAX_ANGLE_DEG,
                snap_frames=sum(f["snap"] in ("X", "Y", "Z") for f in frames))


class Plan:
    def __init__(self, case, track, mode):
        check(case)
        if mode not in ("full", "confirm") or track not in TRACKS:
            raise ValueError("Unknown replay mode or track")
        marker = "confirm" if mode == "confirm" else "stop"
        if marker not in case["markers"]:
            raise ValueError("NO_CONFIRM")
        if any(angle(row[k]) > MAX_ANGLE_DEG for row in case["frames"] for k in TRACKS):
            raise ValueError("ANGLE_LIMIT")
        self.frames = case["frames"][:case["markers"][marker] + 1]
        self.times = [f["ns"] * 1e-9 for f in self.frames]
        self.duration = self.times[-1]
        self.track = track

    def sample(self, seconds):
        i = bisect_left(self.times, seconds)
        if i == 0 or i == len(self.frames):
            return normalized(self.frames[0 if i == 0 else -1][self.track])
        a = normalized(self.frames[i-1][self.track])
        b = normalized(self.frames[i][self.track])
        fraction = (seconds - self.times[i-1]) / (self.times[i] - self.times[i-1])
        if sum(x*y for x, y in zip(a, b)) < 0:
            b = [-v for v in b]
        theta = 2 * math.asin(math.dist(a, b) / 2)
        if theta < 1e-8:
            return b
        left = math.sin((1 - fraction) * theta) / math.sin(theta)
        right = math.sin(fraction * theta) / math.sin(theta)
        return normalized([left*x + right*y for x, y in zip(a, b)])
