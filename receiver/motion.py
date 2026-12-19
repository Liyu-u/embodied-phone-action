"""Local motion-teaching receiver.

This process is intentionally limited to the local simulation-only pose
channel from the original action lab. It accepts one USB client and relative
[w, x, y, z] quaternions in tool coordinates, or the literal ``stop``.
"""

import json
import math
import socketserver
import threading
import time


def decode(line):
    if line.strip() == b"stop":
        return None
    q = json.loads(line)
    if (
        not isinstance(q, list)
        or len(q) != 4
        or not all(type(x) in (int, float) for x in q)
    ):
        raise ValueError()
    n = math.hypot(*q)
    if not 0.98 < n < 1.02:
        raise ValueError()
    w, x, y, z = [v / n if q[0] >= 0 else -v / n for v in q]
    angle = min(math.atan2(math.hypot(x, y, z), w), math.pi / 8)
    s = math.sin(angle) / max(1e-12, math.hypot(x, y, z))
    return (math.cos(angle), x * s, y * s, z * s)


def compose(base, delta):
    w, x, y, z = base
    a, b, c, d = delta
    return [
        w * a - x * b - y * c - z * d,
        w * b + x * a + y * d - z * c,
        w * c - x * d + y * a + z * b,
        w * d + x * c - y * b + z * a,
    ]


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(0.4)
        self.connection.sendall(b"M")
        try:
            while line := self.rfile.readline(160):
                if not line.endswith(b"\n"):
                    break
                self.server.sample = (time.monotonic(), decode(line))
        except (OSError, ValueError, OverflowError):
            pass
        finally:
            self.server.sample = (0, None)


class Receiver(socketserver.TCPServer):
    sample = (0, None)

    def current(self):
        stamp, q = self.sample
        return q if time.monotonic() - stamp < 0.22 else None


def main():
    with Receiver(("127.0.0.1", 8765), Handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        prev = False
        while True:
            q = server.current()
            if q != prev:
                print(q or "STOP", flush=True)
                prev = q
            time.sleep(0.02)


if __name__ == "__main__":
    main()
