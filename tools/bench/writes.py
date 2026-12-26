"""One client of the small writes: a process of its own, so that no client waits for another one's Python.

Usage: writes.py <target> <client> <clients> <seconds> <unmeasured writes>. The target is `http <port> <path>` for line
protocol or `postgres <port>` for an INSERT. Sends one row a request on one connection. Prints "ready" after the
unmeasured writes, which end early after `WARM_SECONDS`, waits for a line on standard input, then writes for `seconds`
and prints one JSON line: the milliseconds of each write, the rows sent in all, and the processor seconds this process
took while measuring.

Exit codes: 0 done, 1 the server refused a row or closed the connection.
"""

import json
import socket
import sys
import time
from collections.abc import Callable, Iterator, Sequence
from contextlib import contextmanager

import workload

ANSWER_BYTES = 65_536
WARM_SECONDS = 2.0


def post(connection: socket.socket, path: str, number: int) -> None:
    """Send the row numbered `number` and wait until the server accepts it; raise OSError when it does not."""
    row = workload.line(number, workload.START_MICROS + number * 1000).encode()
    host = f"127.0.0.1:{connection.getpeername()[1]}"
    head = f"POST {path} HTTP/1.1\r\nHost: {host}\r\nContent-Type: text/plain\r\nContent-Length: {len(row)}\r\n\r\n"
    connection.sendall(head.encode() + row)
    answer = b""
    # 204 has no body: its headers' empty line is its end
    while not answer.endswith(b"\r\n\r\n"):
        part = connection.recv(ANSWER_BYTES)
        answer += part
        if not part or not answer.startswith(b"HTTP/1.1 204"[: len(answer)]):
            raise ConnectionError(f"{path} answered {answer[:300]!r}")


@contextmanager
def writer(target: str) -> Iterator[Callable[[int], None]]:
    """One connection to `target`, as a function that writes the row of a number and returns once it is accepted."""
    protocol, port, *path = target.split(" ")
    if protocol == "http":
        with socket.create_connection(("127.0.0.1", int(port)), timeout=60) as connection:
            yield lambda number: post(connection, path[0], number)
        return
    # its module needs packages that a client over HTTP does without
    from rivals import postgres

    with postgres(int(port)) as session, session.cursor() as cursor:
        insert = "INSERT INTO live VALUES (to_timestamp(%s / 1000000.0), %s, %s, %s, %s, %s)"

        def execute(number: int) -> None:
            micros = workload.START_MICROS + number * 1000
            cursor.execute(insert, (micros, *workload.reading(number)), prepare=True)

        yield execute


def main(argv: Sequence[str] | None = None) -> int:
    """Run one client; see the module's text."""
    target, *numbers = sys.argv[1:] if argv is None else argv
    client, clients, warm, turn = int(numbers[0]), int(numbers[1]), int(numbers[3]), 0
    try:
        with writer(target) as write:
            warm_until = time.monotonic() + WARM_SECONDS
            while turn < warm and time.monotonic() < warm_until:
                write(turn * clients + client)
                turn += 1
            print("ready", flush=True)
            sys.stdin.readline()
            times = []
            processor = time.process_time()
            end = time.perf_counter() + float(numbers[2])
            while (began := time.perf_counter()) < end:
                write(turn * clients + client)
                turn += 1
                times.append((time.perf_counter() - began) * 1000)
            processor = time.process_time() - processor
    except OSError as error:
        print(f"client {client}: {error}", file=sys.stderr)
        return 1
    print(json.dumps({"times": times, "rows": turn, "processor": processor}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
