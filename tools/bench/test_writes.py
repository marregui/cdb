"""Tests of one client of the small writes against a small HTTP server in this process.

Usage: python3 -I tools/bench/test_writes.py.
"""

import json
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import workload


class _Sink(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    status = 204
    rows: list[str]
    paths: list[str]

    def do_POST(self) -> None:
        self.paths.append(self.path)
        self.rows.append(self.rfile.read(int(self.headers["Content-Length"])).decode())
        self.send_response(self.status)
        self.end_headers()

    def log_message(self, *_: object) -> None:
        return


class ClientTest(unittest.TestCase):
    """writes.py, run as a process."""

    def client(self, status: int) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        rows: list[str] = []
        self.paths: list[str] = []
        handler = type("Sink", (_Sink,), {"status": status, "rows": rows, "paths": self.paths})
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        script = str(Path(__file__).with_name("writes.py"))
        command = [sys.executable, script, f"http {server.server_address[1]} /lines?to=here", "1", "8", "0.2", "3"]
        done = subprocess.run(command, input="\n", capture_output=True, text=True, encoding="utf-8", check=False,
                              timeout=30)  # fmt: skip
        return done, rows

    def test_sends_its_own_rows_and_reports_the_measured_ones(self) -> None:
        done, rows = self.client(204)
        self.assertEqual(done.returncode, 0, done.stderr)
        ready, answer = done.stdout.splitlines()
        report = json.loads(answer)
        self.assertEqual(ready, "ready")
        self.assertEqual(len(rows), report["rows"])
        self.assertEqual(set(self.paths), {"/lines?to=here"})
        self.assertEqual(len(report["times"]), report["rows"] - 3)
        numbers = (1, 9, 17)
        self.assertEqual(rows[:3], [workload.line(n, workload.START_MICROS + n * 1000) for n in numbers])

    def test_ends_with_an_error_when_a_row_is_refused(self) -> None:
        done, _ = self.client(400)
        self.assertEqual(done.returncode, 1)
        self.assertIn("400", done.stderr)


if __name__ == "__main__":
    unittest.main()
