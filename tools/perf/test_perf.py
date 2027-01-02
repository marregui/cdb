"""The tests of perf.py: its verdicts, its order of runs and its check of the contracts, without a JVM.

Usage: python3 -I tools/perf/test_perf.py

Exit codes: 0 every test holds, 1 one fails. Reads perf.py; writes to temporary folders.
"""

import argparse
import sys
import tempfile
import unittest
from argparse import Namespace
from contextlib import nullcontext
from unittest import mock
from collections.abc import Mapping
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import perf

BASE = Path("base.jar")
HEAD = Path("head.jar")


class Engines:
    """Stands for the JVMs: gives each engine its times in turn, and notes what ran."""

    def __init__(self, base: list[float], head: list[float]) -> None:
        self.left = {BASE: base, HEAD: head}
        self.ran = []

    def measure(self, engine: Path, name: str) -> Mapping[str, float]:
        """The next time of the engine; nothing once it has none left."""
        self.ran.append(engine)
        times = self.left[engine]
        return {name: times.pop(0)} if times else {}


class VerdictTest(unittest.TestCase):
    """Result.slower: the median of the ratios and the number of rounds that agree decide."""

    def test_judges_by_the_median_and_the_rounds_that_agree(self):
        cases = (
            ("the same", [100, 100, 100, 100, 100], False),
            ("just under the threshold", [109, 109, 109, 109, 109], False),
            ("just over the threshold", [111, 111, 111, 111, 111], True),
            ("one round disagrees", [90, 120, 120, 120, 120], True),
            ("two rounds disagree", [90, 90, 120, 120, 120], False),
            ("one wild round", [100, 100, 100, 100, 900], False),
            ("faster", [50, 50, 50, 50, 50], False),
        )
        for name, head, slower in cases:
            with self.subTest(name):
                self.assertEqual(perf.Result("x", (100,) * 5, tuple(head)).slower(0.10), slower)

    def test_a_benchmark_the_base_lacks_is_new_and_not_slower(self):
        result = perf.Result("ABenchmark.a", (), (100.0,))
        self.assertFalse(result.slower(0.10))
        self.assertIn("| new |", perf.table([result], {}, []))


class CompareTest(unittest.TestCase):
    """compare and confirmed: who runs when, and what a second run decides."""

    def test_the_engine_that_starts_changes_each_round(self):
        engines = Engines([1.0, 2.0], [3.0, 4.0])
        results = perf.compare(engines.measure, BASE, HEAD, ["p.ABenchmark.a"], 2)
        self.assertEqual(engines.ran, [BASE, HEAD, HEAD, BASE])
        self.assertEqual(results, [perf.Result("p.ABenchmark.a", (1.0, 2.0), (3.0, 4.0))])

    def test_a_benchmark_that_fails_in_a_round_is_an_error(self):
        cases = (
            ("never on the head", [1.0, 1.0], []),
            ("once on the head", [1.0, 1.0], [1.0]),
            ("once on the base", [1.0], [1.0, 1.0]),
            ("on neither", [], []),
        )
        for name, base, head in cases:
            with self.subTest(name), self.assertRaises(perf.PerfError):
                perf.compare(Engines(base, head).measure, BASE, HEAD, ["p.ABenchmark.a"], 2)

    def test_a_benchmark_the_base_never_runs_is_new(self):
        results = perf.compare(Engines([], [1.0]).measure, BASE, HEAD, ["p.ABenchmark.a"], 1)
        self.assertEqual(results, [perf.Result("p.ABenchmark.a", (), (1.0,))])

    def test_equal_names_of_two_packages_stay_apart(self):
        names = ["p.XBenchmark.y", "q.XBenchmark.y"]
        results = perf.compare(Engines([1.0, 1.0], [1.0, 2.0]).measure, BASE, HEAD, names, 1)
        self.assertEqual([result.ratios for result in results], [[1.0], [2.0]])

    def test_only_a_second_run_that_agrees_makes_it_slower(self):
        first = [perf.Result("p.ABenchmark.a", (100.0,), (150.0,)), perf.Result("p.ABenchmark.b", (100.0,), (100.0,))]
        names = ["p.ABenchmark.a", "p.ABenchmark.b"]
        for again, slower in ((150.0, {"p.ABenchmark.a"}), (100.0, set())):
            with self.subTest(again=again):
                engines = Engines([100.0], [again])
                found = perf.confirmed(engines.measure, BASE, HEAD, first, names, 0.10)
                self.assertEqual(set(found), slower)
                self.assertEqual(len(engines.ran), 2)


class AcceptedTest(unittest.TestCase):
    """accepted and refused: what the messages of commits let pass."""

    NAME = "dev.marregui.cdb.internal.x.XBenchmark.y commitRows=1"

    def refused(self, messages: str) -> list[str]:
        """The names refused when a benchmark is slower by 1.30."""
        return perf.refused({self.NAME: perf.Result(self.NAME, (100.0,), (130.0,))}, perf.accepted(messages))

    def test_a_slowdown_passes_up_to_the_ratio_a_commit_accepts(self):
        cases = (
            ("no line", "Faster scans\n", [self.NAME]),
            ("accepted", "Checks more\n\nSlower: internal.x.XBenchmark.y 1.35 a second checksum\n", []),
            ("accepted less", "Slower: internal.x.XBenchmark.y 1.20 a second checksum\n", [self.NAME]),
            ("another benchmark", "Slower: internal.x.XBenchmark.z 1.35 a second checksum\n", [self.NAME]),
            ("another package", "Slower: internal.q.XBenchmark.y 1.35 a second checksum\n", [self.NAME]),
            ("two accepted one after the other",
             "Slower: internal.x.XBenchmark.y 1.20 a\nSlower: internal.x.XBenchmark.y 1.10 b\n", []),
        )
        for name, messages, wrong in cases:
            with self.subTest(name):
                self.assertEqual(self.refused(messages), wrong)

    def test_a_line_without_the_form_accepts_nothing_and_stops_nothing(self):
        for line in ("Slower: internal.x.XBenchmark.y", "Slower: internal.x.XBenchmark.y 1.35", "Slower: all 1.35 why"):
            with self.subTest(line):
                self.assertEqual(perf.accepted(f"{line}\nSlower: internal.x.XBenchmark.z 2 why"),
                                 {"internal.x.XBenchmark.z": 2.0})

    def test_the_table_says_which_slowdown_is_accepted(self):
        slower = {self.NAME: perf.Result(self.NAME, (100.0,), (130.0,))}
        self.assertIn("**slower**", perf.table(list(slower.values()), slower, [self.NAME]))
        self.assertIn("slower, accepted", perf.table(list(slower.values()), slower, []))


class CompareBuildsTest(unittest.TestCase):
    """compare_builds: its exit code, and the commits whose messages it reads."""

    NAME = "dev.marregui.cdb.internal.x.XBenchmark.y"

    def exit_code(self, head: str, nanos: float, messages: str) -> tuple[int, list[str]]:
        """The exit code for a head of this time against a base of 100 ns, and the command that read the messages."""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        work = Path(temporary.name)
        jar = work / "engine.jar"
        jar.write_bytes(b"")
        runner = mock.Mock()
        runner.names.return_value = [self.NAME]
        runner.measure.side_effect = lambda files, judged, engine, name: {name: nanos if engine == judged else 100.0}
        arguments = Namespace(base="v1", head=head, only="", rounds=1, threshold=0.10, since="v1", json=None)
        with (mock.patch.object(perf, "engine_jar", return_value=jar), mock.patch.object(perf, "run") as run,
              mock.patch.object(perf, "memory_folder", return_value=nullcontext(work))):
            run.return_value = messages
            return perf.compare_builds(arguments, runner, work), run.call_args.args[0]

    def test_only_a_slowdown_nobody_accepted_fails(self):
        line = "Slower: internal.x.XBenchmark.y 1.35 a second checksum"
        cases = (("same", 100.0, "", 0), ("slower", 130.0, "", 1), ("accepted", 130.0, line, 0))
        for name, nanos, messages, code in cases:
            with self.subTest(name):
                self.assertEqual(self.exit_code("head.jar", nanos, messages)[0], code)

    def test_reads_the_messages_from_since_to_the_head(self):
        for head, commits in (("head.jar", "v1..HEAD"), ("v2", "v1..v2")):
            with self.subTest(head):
                self.assertEqual(self.exit_code(head, 100.0, "")[1][-1], commits)


class ReportTest(unittest.TestCase):
    """times: the names of the results, with their parameters."""

    def test_names_a_benchmark_with_its_parameters(self):
        report = [
            {"benchmark": "a.b.WalBenchmark.scan", "params": {"commitRows": "1"}, "primaryMetric": {"score": 2.5}},
            {"benchmark": "a.b.ABenchmark.alone", "primaryMetric": {"score": 1.0}},
        ]
        self.assertEqual(perf.times(report), {"a.b.WalBenchmark.scan commitRows=1": 2.5, "a.b.ABenchmark.alone": 1.0})


class ArgumentsTest(unittest.TestCase):
    """positive: the number of rounds."""

    def test_refuses_to_measure_nothing(self):
        for text in ("0", "-1"):
            with self.subTest(text), self.assertRaises(argparse.ArgumentTypeError):
                perf.positive(text)
        self.assertEqual(perf.positive("5"), 5)


class NamesTest(unittest.TestCase):
    """misnamed: the benchmarks of a package and its contract name each other."""

    def contract(self, package: str, text: str) -> Path:
        """A checkout whose package has this contract."""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        checkout = Path(temporary.name)
        folder = checkout.joinpath(perf.SOURCES, *package.split("."))
        folder.mkdir(parents=True)
        (folder / "CONTRACT.md").write_text(text, encoding="utf-8")
        return checkout

    def test_reports_what_either_side_lacks(self):
        cases = (
            ("both agree", "| `ABenchmark.a` |", ["p.q.ABenchmark.a"], 0),
            ("the contract lacks one", "| `ABenchmark.a` |", ["p.q.ABenchmark.a", "p.q.ABenchmark.b"], 1),
            ("the contract names one too many", "`ABenchmark.a` `ABenchmark.b`", ["p.q.ABenchmark.a"], 1),
            ("no benchmark at all", "`ABenchmark.a`", [], 1),
            ("a package without a contract", "", ["p.r.ABenchmark.a"], 1),
        )
        for name, text, benchmarks, wrong in cases:
            with self.subTest(name):
                self.assertEqual(len(perf.misnamed(benchmarks, self.contract("p.q", text))), wrong)


if __name__ == "__main__":
    unittest.main()
