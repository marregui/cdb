"""Tests of the drivers in rivals.py that need no database: values as they are compared, memory, and what is sent.

Usage: python3 -I tools/bench/test_rivals.py. Starts no database and needs no package.
"""

import sys
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import engines
import rivals
import workload


class ValuesTest(unittest.TestCase):
    """The times each database answers, as the text the answers are compared by."""

    def test_turns_every_spelling_of_a_time_into_one(self) -> None:
        expected = "2026-01-01T00:00:00.000005Z"
        self.assertEqual(rivals._time_of(workload.START_MICROS + 5), expected)
        self.assertEqual(rivals._utc("2026-01-01T00:00:00.000005"), expected)
        self.assertEqual(rivals._utc("2026-01-01T00:00:00"), "2026-01-01T00:00:00.000000Z")

    def test_leaves_other_values_alone(self) -> None:
        for value in ("s0042", 3, 2.5, None):
            with self.subTest(value):
                self.assertEqual((rivals._time_of(value), rivals._utc(value)), (value, value))


class MemoryTest(unittest.TestCase):
    """rivals.group_mb."""

    def test_counts_shared_buffers_as_memory_and_not_as_files(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            stat = Path(folder, "memory.stat")
            sizes = {"anon": 10, "file": 900, "file_mapped": 30, "shmem": 25}
            stat.write_text("".join(f"{k} {v * engines.MEGABYTE}\n" for k, v in sizes.items()), encoding="utf-8")
            self.assertEqual(rivals.group_mb(stat), (40.0, 5.0))
            self.assertEqual(rivals.group_mb(Path(folder, "missing")), (0.0, 0.0))


class TimescaleDbTest(unittest.TestCase):
    """rivals.TimescaleDb.stop."""

    def test_removes_its_container_even_when_the_stop_fails(self) -> None:
        engine = rivals.TimescaleDb("t", engines.Setup(Path("home"), Path("files"), 1024, 1, 7), "image")
        failed = mock.patch.object(engines.Engine, "stop", side_effect=engines.EngineError("was killed"))
        with failed, mock.patch.object(rivals.subprocess, "run") as run, self.assertRaises(engines.EngineError):
            engine.stop()
        self.assertEqual(run.call_args.args[0], ["docker", "rm", "--force", "cdb-bench-timescaledb-7"])


class InfluxDbTest(unittest.TestCase):
    """rivals.InfluxDb.load."""

    def test_sends_every_line_of_every_file_once(self) -> None:
        sent: list[bytes] = []

        class Quiet(rivals.InfluxDb):
            # keeps what it would send
            @contextmanager
            def sender(self):
                yield sent.append

            def settle(self, table: str, rows: int) -> None:
                return

        with tempfile.TemporaryDirectory() as folder, mock.patch.object(rivals, "LINES_A_REQUEST", 2):
            for day in range(workload.DAYS):
                name = Path(folder, workload.file_name("readings", day)).with_suffix(".lp")
                name.write_text(f"{day} a\n{day} b\n{day} c\n", encoding="utf-8")
            Quiet("InfluxDB", engines.Setup(Path(folder), Path(folder), 1024, 1, 1), Path(folder)).load("readings", 90)
        self.assertEqual(len(sent), 2 * workload.DAYS)
        lines = sorted(b"".join(sent).decode().splitlines())
        self.assertEqual(lines, sorted(f"{day} {part}" for day in range(workload.DAYS) for part in "abc"))


if __name__ == "__main__":
    unittest.main()
