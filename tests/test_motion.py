import math
import socket
import threading
import time

import pytest

from receiver.motion import Handler, Receiver, compose, decode


def test_limit():
    assert decode(b"[-1,0,0,0]") == (1, 0, 0, 0)
    assert decode(b"[0,1,0,0]")[0] == pytest.approx(math.cos(math.pi / 8))
    assert compose([1, 0, 0, 0], [0, 1, 0, 0]) == [0, 1, 0, 0]


@pytest.mark.parametrize(
    "line",
    [b"[NaN,0,0,0]", b"{}", b"[0,0,0,0]", b"[true,0,0,0]"],
)
def test_invalid(line):
    with pytest.raises(ValueError):
        decode(line)


def test_loop():
    with Receiver(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.handle_request)
        thread.start()
        with socket.create_connection(server.server_address) as client:
            for msg, active in [
                (b"[1,0,0,0]", True),
                (b"stop", False),
                (b"[1,0,0,0]", True),
            ]:
                client.sendall(msg + b"\n")
                time.sleep(0.06)
                assert bool(server.current()) == active
            time.sleep(0.24)
            assert server.current() is None
        thread.join(1)
        assert not thread.is_alive()
