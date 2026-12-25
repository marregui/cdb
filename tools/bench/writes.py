"""One client of the small writes: a process of its own, so that no client waits for another one's Python.

Usage: writes.py <port> <client> <clients> <seconds> <unmeasured writes>. Sends one row a request to POST /write on one
connection. Prints "ready" after the unmeasured writes, waits for a line on standard input, then writes for `seconds`
and prints one JSON line: the milliseconds of each write, the rows sent in all, and the processor seconds this process
took while measuring.

Exit codes: 0 done, 1 the server refused a row or closed the connection.
"""

import json
import socket
import sys
import time
from collections.abc import Sequence

import workload

ANSWER_BYTES = 65_536


def write(connection: socket.socket, client: int, clients: int, turn: int) -> None:
    """Send the client's row number `turn` and wait until the server accepts it; raise OSError when it does not."""
    number = turn * clients + client
    row = workload.line(number, workload.START_MICROS + number * 1000).encode()
    host = f"127.0.0.1:{connection.getpeername()[1]}"
    head = f"POST /write HTTP/1.1\r\nHost: {host}\r\nContent-Type: text/plain\r\nContent-Length: {len(row)}\r\n\r\n"
    connection.sendall(head.encode() + row)
    answer = b""
    # 204 has no body: its headers' empty line is its end
    while not answer.endswith(b"\r\n\r\n"):
        part = connection.recv(ANSWER_BYTES)
        answer += part
        if not part or not answer.startswith(b"HTTP/1.1 204"[: len(answer)]):
            raise ConnectionError(f"/write answered {answer[:300]!r}")


def main(argv: Sequence[str] | None = None) -> int:
    """Run one client; see the module's text."""
    port, client, clients, seconds, warm = map(float, sys.argv[1:] if argv is None else argv)
    client, clients, turn = int(client), int(clients), int(warm)
    try:
        with socket.create_connection(("127.0.0.1", int(port)), timeout=60) as connection:
            for unmeasured in range(turn):
                write(connection, client, clients, unmeasured)
            print("ready", flush=True)
            sys.stdin.readline()
            times = []
            processor = time.process_time()
            end = time.perf_counter() + seconds
            while (began := time.perf_counter()) < end:
                write(connection, client, clients, turn)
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
