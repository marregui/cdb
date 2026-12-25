"""Tests of the benchmark's own logic: when two answers agree, what the tables print, and what the data holds.

Usage: python3 -I tools/bench/test_bench.py. Starts no database and needs no package.
"""

import contextlib
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from itertools import pairwise
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import bench
import engines
import workload


class AnswersTest(unittest.TestCase):
    """bench.same and bench.check."""

    def test_says_when_two_answers_agree(self) -> None:
        cases = (
            ("a sum in another order", [[1.0]], [[1.0 + 1e-12]], 1e-9, True),
            ("another number", [[1.0]], [[1.001]], 1e-9, False),
            ("within a wide tolerance", [[99.0]], [[99.5]], 1e-2, True),
            ("a long and a double", [[3]], [[3.0]], 1e-9, True),
            ("another text", [["g01", 1]], [["g02", 1]], 1e-2, False),
            ("a row too few", [["g01"], ["g02"]], [["g01"]], 1e-2, False),
            ("NULL and zero", [[None]], [[0]], 1e-2, False),
        )
        for name, left, right, tolerance, expected in cases:
            with self.subTest(name):
                self.assertEqual(bench.same(left, right, tolerance), expected)

    def test_refuses_answers_that_differ_or_are_empty(self) -> None:
        query = workload.QUERIES[0]
        bench.check(query, {"a": [["g", 1]], "b": [["g", 1]]})
        for name, answers in (
            ("the last engine differs", {"a": [["g", 1]], "b": [["g", 1]], "c": [["g", 2]]}),
            ("no engine answers a row", {"a": [], "b": []}),
        ):
            with self.subTest(name), self.assertRaises(bench.AnswersDiffer):
                bench.check(query, answers)


class TablesTest(unittest.TestCase):
    """bench.tables and bench.number."""

    def test_prints_the_median_and_the_spread_and_leaves_missing_cells_empty(self) -> None:
        printed = bench.tables({"load s": {"cdb": [3.0, 1.0, 2.0], "DuckDB": [1234.4]}, "start s": {"cdb": [0.25]}})
        self.assertEqual(
            printed.splitlines()[2:],
            ["| load s | 2 (1–3) | 1,234 (1,234–1,234) |", "| start s | 0.25 (0.25–0.25) |  |"],
        )


class OrdersTest(unittest.TestCase):
    """bench.ORDERS, bench.WRITE_ORDERS and bench.in_turn."""

    def test_gives_every_engine_every_place_and_every_neighbour_equally_often(self) -> None:
        for name, orders, times in (("questions", bench.ORDERS, 2), ("writes", bench.WRITE_ORDERS, 1)):
            count = len(orders[0])
            places = [(place, engine) for order in orders for place, engine in enumerate(order)]
            follows = [pair for order in orders for pair in pairwise(order)]
            with self.subTest(name):
                self.assertEqual({places.count(p) for p in places}, {times})
                self.assertEqual(len(set(places)), count * count)
                self.assertEqual({follows.count(p) for p in follows}, {times})
                self.assertEqual(len(set(follows)), count * (count - 1))

    def test_starts_the_orders_again_after_the_last(self) -> None:
        self.assertEqual(bench.in_turn("abcd", bench.WRITE_ORDERS, 5), list("bcad"))


class _OneAnswer(BaseHTTPRequestHandler):
    # closes each connection after one answer without saying so, as a server does with an idle one
    protocol_version = "HTTP/1.1"

    def do_GET(self) -> None:
        self.send_response(200)
        self.send_header("Content-Length", "17")
        self.end_headers()
        self.wfile.write(b'{"dataset":[[1]]}')
        self.close_connection = True

    def log_message(self, *_: object) -> None:
        return


class ServerTest(unittest.TestCase):
    """engines.Cdb's kept connection."""

    def test_opens_another_connection_once_the_kept_one_was_idle(self) -> None:
        server = HTTPServer(("127.0.0.1", 0), _OneAnswer)
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        setup = engines.Setup(Path("home"), Path("files"), 1024, 1, server.server_address[1])
        engine = engines.Cdb("cdb", setup, "java", Path("cdb.jar"))
        self.addCleanup(engine.disconnect)
        with mock.patch.object(engines, "IDLE_SECONDS", -1):
            self.assertEqual([engine.ask("SELECT 1"), engine.ask("SELECT 1")], [[[1]], [[1]]])


class _Child(engines.Cdb):
    # an engine that is a small Python program, in place of a server
    def command(self) -> list[str]:
        return [sys.executable, "-c", self.java]

    def ask(self, sql: str) -> list[list[object]]:
        return []


class StopTest(unittest.TestCase):
    """bench.started and engines.Engine.stop."""

    def child(self, program: str) -> engines.Engine:
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        return _Child("child", engines.Setup(Path(home.name), Path("files"), 1024, 1, 1), program, Path("cdb.jar"))

    def test_refuses_an_engine_that_did_not_end_well(self) -> None:
        with self.assertRaisesRegex(engines.EngineError, "exit code 3"):
            engine = self.child("exit(3)")
            with bench.started(engine):
                engine.process.wait(timeout=30)

    def test_keeps_the_first_error_when_the_stop_fails_too(self) -> None:
        engine = self.child("exit(3)")
        with mock.patch("sys.stderr"), self.assertRaisesRegex(ValueError, "first"), bench.started(engine):
            engine.process.wait(timeout=30)
            raise ValueError("first")

    def test_kills_an_engine_that_does_not_stop_and_refuses_its_run(self) -> None:
        engine = self.child(
            "import pathlib, signal, time; signal.signal(15, signal.SIG_IGN); "
            "pathlib.Path('up').touch(); time.sleep(60)"
        )
        up = Path(engine.setup.home, "up")
        with (
            contextlib.chdir(engine.setup.home),
            mock.patch.object(engines, "STOP_SECONDS", 0.3),
            self.assertRaisesRegex(engines.EngineError, "was killed"),
            bench.started(engine),
        ):
            deadline = time.monotonic() + 30
            while not up.exists() and time.monotonic() < deadline:
                time.sleep(0.01)


class _Library(engines.DuckDb):
    # a DuckDB child that prints what the name holds, then waits for the end of its input
    def command(self) -> list[str]:
        return [sys.executable, "-c", f"import sys; print({self.name!r}, end='', flush=True); sys.stdin.readlines()"]


class LibraryTest(unittest.TestCase):
    """engines.DuckDb.timed, with a small child in the place of DuckDB's."""

    def timed(self, printed: str) -> object:
        with tempfile.TemporaryDirectory() as home:
            engine = _Library(printed, engines.Setup(Path(home), Path("files"), 1024, 1, 1))
            engine.process = engine._spawn(subprocess.DEVNULL)
            self.addCleanup(engine.process.stdout.close)
            self.addCleanup(engine.process.stdin.close)
            try:
                return engine.timed("SELECT 1")
            finally:
                engine.process.kill()
                engine.process.wait()

    def test_reads_an_answer_and_its_time(self) -> None:
        self.assertEqual(self.timed('{"rows": [[1]], "ms": 0.5}\n'), ([[1]], 0.5))

    def test_ends_a_child_that_stops_within_its_answer(self) -> None:
        with mock.patch.object(engines, "ASK_SECONDS", 0.5), self.assertRaisesRegex(engines.EngineError, "was killed"):
            self.timed('{"rows": ')


class DiskTest(unittest.TestCase):
    """engines.blocks_mb."""

    def test_counts_a_file_with_two_names_once(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder, "a")
            file.write_bytes(b"x" * engines.MEGABYTE)
            alone = engines.blocks_mb([Path(folder)])
            Path(folder, "b").hardlink_to(file)
            self.assertGreaterEqual(alone, 1)
            self.assertEqual(engines.blocks_mb([Path(folder)]), alone)


class WorkloadTest(unittest.TestCase):
    """workload's questions, row counts and line protocol."""

    def test_every_question_has_its_own_name_and_three_dialects(self) -> None:
        self.assertEqual(len({query.name for query in workload.QUERIES}), len(workload.QUERIES))
        for query in workload.QUERIES:
            with self.subTest(query.name):
                self.assertNotIn("count()", query.duckdb)
                self.assertNotIn("SAMPLE BY", query.duckdb)

    def test_counts_the_rows_of_whole_days(self) -> None:
        self.assertEqual(workload.rows_of("readings", 1_000_000), 999_990)
        self.assertEqual(workload.rows_of("calibrations", 5), 30_000)
        self.assertEqual(workload.rows_of("events", 1_000_000), 99_990)

    def test_writes_a_reading_in_line_protocol(self) -> None:
        self.assertEqual(
            workload.line(1024, 5),
            "live,sensor=s0024,gateway=g04 temperature=61.0,vibration=6.1,status=0i 5000",
        )


if __name__ == "__main__":
    unittest.main()
