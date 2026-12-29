"""Tests of the mutation runner on a small checkout, with a stub in Gradle's place.

Usage: python3 -I tools/mutate/test_mutate.py.
"""

import contextlib
import io
import json
import shlex
import signal
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import mutate

SOURCE = "engine/src/main/java/A.java"
# the line ends are part of what must be restored
ORIGINAL = b"class A {\r\n  int a = 1;\r\n  int b = 2; // twice\r\n  int c = 3; // twice\r\n}\r\n"
CALLS = "calls.txt"

# Runs in the copy like ./gradlew: what the source holds says how the run ends. Its calls go beside the checkout.
STUB = '''
import pathlib, sys, time
calls = pathlib.Path(sys.argv[1])
arguments = sys.argv[2:]
source = pathlib.Path("engine/src/main/java/A.java").read_text(encoding="utf-8")
with calls.open("a", encoding="utf-8") as out:
    out.write(f"{pathlib.Path.cwd().name} {' '.join(arguments)}\\n")
again = "--rerun" in arguments
if "HANG" in source or again and pathlib.Path("hangs-again").exists():
    time.sleep(60)
if "NOCOMPILE" in source:
    print("Execution failed for task ':engine:compileJava'.\\n> Compilation failed; see the compiler output below.")
    sys.exit(1)
if "CRASH" in source or again and pathlib.Path("crashes-again").exists():
    print("* What went wrong:\\nthe daemon went away")
    sys.exit(1)
if "NOTESTS" in source:
    sys.exit(0)
fails = "FAIL" in source or pathlib.Path("broken").exists()
# passes in the run without a mutant, and never after it
flaky = pathlib.Path("flaky").exists() and len(calls.read_text(encoding="utf-8").splitlines()) > 1
failed = fails or flaky
failure = '<failure message="no"/>'
cases = {"adds()": failure if fails else "", "other()": failure if flaky else ""}
if "SKIP" in source:
    cases = {"adds()": "<skipped/>"}
folder = pathlib.Path("engine/build/test-results/test")
folder.mkdir(parents=True)
(folder / "TEST-p.ATest.xml").write_text(
    "<testsuite>" + "".join(f'<testcase classname="p.ATest" name="{name}">{child}</testcase>'
                            for name, child in cases.items()) + "</testsuite>", encoding="utf-8")
sys.exit(1 if failed else 0)
'''


def mutant(name: str, find: str, replace: str, tests: str = "*ATest", file: str = SOURCE) -> str:
    # a JSON string is a TOML string too
    values = {"id": name, "file": file, "find": find, "replace": replace, "tests": [tests]}
    return "[[mutant]]\n" + "".join(f"{key} = {json.dumps(value)}\n" for key, value in values.items())


class MutateTest(unittest.TestCase):
    """mutate.main on a checkout of one file."""

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.base = Path(folder.name).resolve()
        self.root = self.base / "checkout"
        self.source = self.root / SOURCE
        self.source.parent.mkdir(parents=True)
        self.source.write_bytes(ORIGINAL)
        self.work = self.base / "work"
        self.json = self.base / "result.json"
        self.stub = self.base / "stub.py"
        self.stub.write_text(STUB, encoding="utf-8")

    def arguments(self, *mutants: str, options: tuple[str, ...] = ()) -> list[str]:
        file = self.base / "mutants.toml"
        file.write_text("\n".join(mutants), encoding="utf-8")
        gradle = shlex.join([sys.executable, str(self.stub), str(self.base / CALLS)])
        return [str(file), "--root", str(self.root), "--work", str(self.work), "--json", str(self.json),
                "--gradle", gradle, *options]

    def run_tool(self, *mutants: str, options: tuple[str, ...] = ()) -> int:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = mutate.main(self.arguments(*mutants, options=options))
        self.out, self.err = out.getvalue(), err.getvalue()
        return code

    def rows(self) -> list[dict[str, object]]:
        return json.loads(self.json.read_text(encoding="utf-8"))["mutants"]

    def calls(self) -> list[str]:
        return (self.base / CALLS).read_text(encoding="utf-8").splitlines()

    def test_each_outcome_and_its_exit_code(self) -> None:
        cases = (
            ("caught", "FAIL", 0, ["p.ATest.adds()"], ""),
            ("no-compile", "NOCOMPILE", 0, [], ""),
            ("survived", "2 - 1", 1, [], ""),
            ("timeout", "HANG", 1, [], "no end after 3 s"),
            ("error", "CRASH", 2, [], "Gradle ended with 1 and no failed test: the daemon went away"),
            ("error", "NOTESTS", 2, [], "no test ran"),
            ("error", "SKIP", 2, [], "no test ran"),
        )
        for outcome, text, code, tests, detail in cases:
            with self.subTest(text):
                self.assertEqual(code, self.run_tool(mutant("m", "a = 1", text), options=("--timeout", "3")), self.err)
                [row] = self.rows()
                self.assertEqual((outcome, tests, detail), (row["outcome"], row["tests"], row["detail"]))
                line = self.out.splitlines()[1]
                self.assertEqual(["m", outcome], line.split()[:2])
                self.assertTrue(line.endswith("".join(tests) or detail or str(row["seconds"])), line)
                self.assertFalse(self.work.exists())

    def test_the_worst_outcome_gives_the_exit_code(self) -> None:
        caught, survived = mutant("c", "a = 1", "FAIL"), mutant("s", "a = 1", "a = 7")
        self.assertEqual(1, self.run_tool(survived, caught))
        self.assertEqual(2, self.run_tool(survived, mutant("e", "absent", "x"), caught))
        self.assertEqual(["survived", "error", "caught"], [row["outcome"] for row in self.rows()])

    def test_a_test_that_fails_without_the_mutant_too_does_not_count(self) -> None:
        (self.root / "flaky").touch()
        cases = (("a = 7", 1, "flaky", ["p.ATest.other()"]), ("FAIL", 0, "caught", ["p.ATest.adds()"]))
        for text, code, outcome, tests in cases:
            with self.subTest(outcome):
                (self.base / CALLS).unlink(missing_ok=True)
                self.assertEqual(code, self.run_tool(mutant("m", "a = 1", text)), self.err)
                self.assertEqual([(outcome, tests)], [(row["outcome"], row["tests"]) for row in self.rows()])
                self.assertEqual(["m", outcome], self.out.splitlines()[1].split()[:2])
                self.assertTrue(self.out.rstrip().endswith(tests[0]), self.out)

    def test_a_mutant_is_not_caught_when_the_second_run_does_not_tell(self) -> None:
        prefix = "the failing tests, run again without the mutant: "
        cases = (("hangs-again", 1, "timeout", "no end after 3 s", "copy-after-m"),
                 ("crashes-again", 2, "error", "Gradle ended with 1 and no failed test: the daemon went away",
                  "copy-1"))
        for name, code, outcome, detail, copy in cases:
            with self.subTest(name):
                (self.base / CALLS).unlink(missing_ok=True)
                (self.root / name).touch()
                mutants = mutant("m", "a = 1", "FAIL"), mutant("next", "a = 1", "a = 7")
                self.assertEqual(code, self.run_tool(*mutants, options=("--timeout", "3")))
                (self.root / name).unlink()
                self.assertEqual([(outcome, prefix + detail), ("survived", "")],
                                 [(row["outcome"], row["detail"]) for row in self.rows()])
                self.assertEqual(copy, self.calls()[-1].split()[0])

    def test_the_pattern_of_a_failing_test(self) -> None:
        cases = (("p.ATest.adds()", "p.ATest.adds"), ("p.ATest$In.adds(Path, int)", "p.ATest$In.adds"),
                 ("p.ATest.counts [1] 7.5, (h)\n", "p.ATest.counts"), ("p.ATest.[1] 7.5", "p.ATest"),
                 ("p.ATest.adds two numbers", "p.ATest"), ("p.ATest.initializationError", "p.ATest"))
        for test, pattern in cases:
            with self.subTest(test):
                self.assertEqual(pattern, mutate.pattern_of(test))

    def test_the_text_must_occur_once(self) -> None:
        cases = (("absent", "the text to find does not occur"), ("// twice", "the text to find occurs more than once"))
        for find, detail in cases:
            with self.subTest(find):
                self.assertEqual(2, self.run_tool(mutant("m", find, "FAIL")))
                self.assertEqual([("error", detail)], [(row["outcome"], row["detail"]) for row in self.rows()])
        # the runs without a mutant only
        self.assertEqual(2, len(self.calls()))

    def test_matches_that_overlap_are_more_than_one(self) -> None:
        self.source.write_bytes(b"aaa")
        with self.assertRaisesRegex(ValueError, "more than once"):
            with mutate.applied(mutate.Mutant("m", SOURCE, "aa", "b", ("t",)), self.root):
                self.fail("the mutant was applied")
        self.assertEqual(b"aaa", self.source.read_bytes())

    def test_the_file_is_restored_and_the_checkout_never_written(self) -> None:
        # the second would be caught if the first were still there
        code = self.run_tool(mutant("first", "a = 1", "FAIL"), mutant("second", "b = 2", "b = 7"), options=("--keep",))
        self.assertEqual(1, code)
        self.assertEqual(["caught", "survived"], [row["outcome"] for row in self.rows()])
        self.assertEqual(ORIGINAL, (self.work / "copy-1" / SOURCE).read_bytes())
        self.assertEqual(ORIGINAL, self.source.read_bytes())
        self.assertFalse((self.root / "engine/build").exists())
        self.assertTrue((self.work / "logs/first.log").is_file())

    def test_a_file_that_is_not_restored_ends_the_run(self) -> None:
        change = mutate.Mutant("m", SOURCE, "a = 1", "a = 7", ("t",))
        with mock.patch.object(Path, "write_bytes", lambda *_: 0):
            with self.assertRaisesRegex(mutate.MutateError, "was not restored"):
                with mutate.applied(change, self.root):
                    self.source.write_text("else", encoding="utf-8")

    def test_the_file_is_restored_when_the_run_raises(self) -> None:
        change = mutate.Mutant("m", SOURCE, "a = 1", "a = 7", ("t",))
        with self.assertRaises(KeyError):
            with mutate.applied(change, self.root):
                self.assertEqual(ORIGINAL.replace(b"a = 1", b"a = 7"), self.source.read_bytes())
                raise KeyError
        self.assertEqual(ORIGINAL, self.source.read_bytes())

    def test_a_test_that_fails_without_a_mutant_ends_the_run(self) -> None:
        (self.root / "broken").touch()
        self.assertEqual(2, self.run_tool(mutant("m", "a = 1", "FAIL")))
        self.assertIn("fail without a mutant:\n  p.ATest.adds()", self.err)
        self.assertEqual("", self.out)
        self.assertEqual(1, len(self.calls()))
        self.assertFalse(self.work.exists())

    def test_the_patterns_run_together_first_then_each_mutants_own_and_what_failed(self) -> None:
        self.run_tool(mutant("m", "a = 1", "FAIL", "*A"), mutant("n", "a = 1", "FAIL", "*B"),
                      mutant("o", "b = 2", "FAIL", "*A"))
        prefix = "copy-1 --no-watch-fs :engine:test --tests"
        again = "copy-1 --no-watch-fs :engine:test --rerun --tests p.ATest.adds"
        expected = [f"{prefix} *A --tests *B", f"{prefix} *A", again, f"{prefix} *B", again, f"{prefix} *A", again]
        self.assertEqual(expected, self.calls())

    def test_a_parameterized_case_is_named_with_its_method(self) -> None:
        trace = "no\n\tat p.Asserts.that(Asserts.java:1)\n\tat app//p.ATest.helps(ATest.java:9)\n" \
                "\tat app//p.ATest.counts(ATest.java:5)\n\tat java.base/java.lang.Thread.run(Thread.java:1)\n"
        cases = (("[1] 7, h", trace, "p.ATest.counts [1] 7, h"), ("[1] 7, h", "no", "p.ATest.[1] 7, h"),
                 ("adds()", trace, "p.ATest.adds()"))
        for name, text, expected in cases:
            with self.subTest(expected):
                self.assertEqual(expected, mutate.test_name("p.ATest", name, text))

    def test_a_copy_leaves_out_what_builds_leave(self) -> None:
        for name in ("build/a", ".gradle/a", ".git/a", "engine/build/a", "engine/build.gradle.kts", "docs/a"):
            file = self.root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.touch()
        (self.root / "link").symlink_to("docs/a")
        copy = mutate.copy_tree(self.root, self.base / "copy")
        files = {str(path.relative_to(copy)) for path in copy.rglob("*") if not path.is_dir()}
        self.assertEqual({SOURCE, "engine/build.gradle.kts", "docs/a", "link"}, files)
        self.assertTrue((copy / "link").is_symlink())

    def test_the_task_is_that_of_the_files_module(self) -> None:
        for file, module in (("src/main/A.java", ""), ("engine/src/main/A.java", "engine"), ("a/b/src/A.java", "a/b")):
            with self.subTest(file):
                self.assertEqual(module, mutate.Mutant("m", file, "a", "b", ("t",)).module)

    def test_jobs_run_at_once_in_copies_of_their_own(self) -> None:
        mutants = [mutant(f"m{number}", "a = 1", "HANG") for number in range(3)]
        start = time.monotonic()
        self.assertEqual(1, self.run_tool(*mutants, options=("--jobs", "3", "--timeout", "3")))
        self.assertLess(time.monotonic() - start, 9)
        self.assertEqual({"copy-1", "copy-2", "copy-3"}, {call.split()[0] for call in self.calls()[1:]})
        self.assertEqual(["m0", "m1", "m2"], [row["id"] for row in self.rows()])

    def test_the_rows_are_recorded_by_the_thread_that_called(self) -> None:
        threads: list[threading.Thread] = []
        write_json = mutate.write_json

        def write_and_note(path: Path, rows: list[mutate.Row]) -> None:
            threads.append(threading.current_thread())
            write_json(path, rows)

        mutants = [mutant(f"m{number}", "a = 1", "FAIL") for number in range(3)]
        with mock.patch.object(mutate, "write_json", write_and_note):
            self.assertEqual(0, self.run_tool(*mutants, options=("--jobs", "2")))
        self.assertEqual([threading.current_thread()] * 3, threads)
        self.assertEqual(["m0", "m1", "m2"], [row["id"] for row in self.rows()])

    def test_a_run_that_fails_keeps_the_row_of_another_that_ends(self) -> None:
        both_run = threading.Barrier(2)

        def try_or_fail(change: mutate.Mutant, gradle: mutate.Gradle, _copy: Path, _log: Path) -> mutate.Row:
            both_run.wait(30)
            if change.id == "fails":
                raise mutate.MutateError("the file was not restored")
            # ends only once the failure has stopped the run
            self.assertTrue(gradle.stop.wait(30))
            return mutate.Row(change.id, change.file, mutate.Outcome.SURVIVED, 0.0, (), "")

        with mock.patch.object(mutate, "try_mutant", try_or_fail):
            code = self.run_tool(mutant("fails", "a = 1", "a = 7"), mutant("ends", "a = 1", "a = 7"),
                                 options=("--jobs", "2"))
        self.assertEqual(2, code)
        self.assertEqual([("ends", "survived")], [(row["id"], row["outcome"]) for row in self.rows()])

    def test_a_copy_whose_run_hung_is_not_used_again(self) -> None:
        self.run_tool(mutant("hung", "a = 1", "HANG"), mutant("next", "a = 1", "FAIL"), options=("--timeout", "3"))
        self.assertEqual(["copy-1", "copy-1", "copy-after-hung", "copy-after-hung"],
                         [call.split()[0] for call in self.calls()])
        self.assertEqual(["timeout", "caught"], [row["outcome"] for row in self.rows()])

    def test_the_command_gets_the_path_of_the_copy(self) -> None:
        gradle = shlex.join([sys.executable, str(self.stub), str(self.base / CALLS), "{copy}"])
        self.assertEqual(0, self.run_tool(mutant("m", "a = 1", "FAIL"), options=("--gradle", gradle)))
        self.assertIn(f" {self.work / 'copy-1'} --no-watch-fs ", self.calls()[0])

    def test_refuses_a_work_folder_it_must_not_remove(self) -> None:
        used = self.base / "used"
        used.mkdir()
        (used / "notes.txt").touch()
        for work, message in ((self.root / "build", "inside the checkout"), (self.root, "inside the checkout"),
                              (used, "not an empty folder")):
            with self.subTest(work.name):
                self.work = work
                self.assertEqual(2, self.run_tool(mutant("m", "a = 1", "FAIL")))
                self.assertIn(message, self.err)
        self.assertTrue((used / "notes.txt").exists())
        self.assertFalse((self.root / "build").exists())

    def test_refuses_a_mutants_file_that_is_not_well_formed(self) -> None:
        good = mutant("m", "a", "b")
        cases = {
            "empty": ("", "must hold"),
            "not TOML": ("[[mutant", "mutants.toml"),
            "an unknown table": (good + "[other]\n", "must hold"),
            "a missing key": ("[[mutant]]\nid = 'm'\n", "must have the keys"),
            "an unknown key": (good + "note = 'x'\n", "must have the keys"),
            "an id taken": (good + good, "is taken"),
            "an id that is a path": (mutant("../m", "a", "b"), "the id"),
            "no change": (mutant("m", "a", "a"), "equal to replace"),
            "nothing to find": (mutant("m", "", "a"), "must not be empty"),
            "a file outside": (mutant("m", "a", "b", file="../engine/src/A.java"), "must be a path"),
            "a file of no module": (mutant("m", "a", "b", file="docs/A.java"), "must be a path"),
            "no pattern": (mutant("m", "a", "b", ""), "at least one"),
        }
        for name, (text, message) in cases.items():
            with self.subTest(name):
                self.assertEqual(2, self.run_tool(text))
                self.assertIn(message, self.err)
        self.assertFalse((self.base / CALLS).exists())

    def test_a_kill_stops_gradle_and_removes_the_copies(self) -> None:
        script = str(Path(mutate.__file__))
        with subprocess.Popen([sys.executable, "-I", script, *self.arguments(mutant("m", "a = 1", "HANG"))],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as tool:
            self.addCleanup(tool.kill)
            deadline = time.monotonic() + 30
            while not (self.base / CALLS).exists() or len(self.calls()) < 2:
                self.assertLess(time.monotonic(), deadline, "the mutant's run did not start")
                time.sleep(0.05)
            tool.send_signal(signal.SIGTERM)
            self.assertEqual(130, tool.wait(30))
        self.assertFalse(self.work.exists())

    def test_an_interrupted_run_keeps_the_rows_it_has(self) -> None:
        mutants = mutant("c", "a = 1", "FAIL"), mutant("s", "a = 1", "a = 7"), mutant("h", "a = 1", "HANG")
        ended = [("c", "caught"), ("s", "survived")]
        for number in (signal.SIGINT, signal.SIGTERM):
            with self.subTest(number.name):
                (self.base / CALLS).unlink(missing_ok=True)
                self.json.unlink(missing_ok=True)
                with subprocess.Popen([sys.executable, "-I", mutate.__file__, *self.arguments(*mutants)],
                                      stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                                      encoding="utf-8") as tool:
                    self.addCleanup(tool.kill)
                    deadline = time.monotonic() + 30
                    # without a mutant, c, c's failing test again, s, h
                    while not (self.base / CALLS).exists() or len(self.calls()) < 5:
                        self.assertLess(time.monotonic(), deadline, "the last mutant's run did not start")
                        time.sleep(0.05)
                    before = self.rows() if self.json.exists() else []
                    tool.send_signal(number)
                    out, _ = tool.communicate(timeout=30)
                # written as each ends, so that a run that is killed outright leaves them too
                self.assertEqual(ended, [(row["id"], row["outcome"]) for row in before])
                self.assertEqual(130, tool.returncode)
                self.assertEqual(ended, [(row["id"], row["outcome"]) for row in self.rows()])
                self.assertEqual(ended, [tuple(line.split()[:2]) for line in out.splitlines()[1:]])

    def test_a_run_that_fails_keeps_the_rows_it_has(self) -> None:
        copy_tree = mutate.copy_tree

        def copy_or_run_out_of_time(source: Path, target: Path) -> Path:
            if target.name.startswith("copy-after-"):
                raise subprocess.TimeoutExpired("cp", 1)
            return copy_tree(source, target)

        with mock.patch.object(mutate, "copy_tree", copy_or_run_out_of_time):
            code = self.run_tool(mutant("h", "a = 1", "HANG"), options=("--timeout", "3"))
        self.assertEqual(2, code)
        self.assertEqual(["timeout"], [row["outcome"] for row in self.rows()])
        self.assertEqual(["h", "timeout"], self.out.splitlines()[1].split()[:2])


class ExampleTest(unittest.TestCase):
    """example.toml against the sources beside it."""

    def test_every_mutant_applies(self) -> None:
        root = Path(__file__).resolve().parents[2]
        for change in mutate.read_mutants(Path(__file__).with_name("example.toml")):
            with self.subTest(change.id):
                self.assertEqual(1, (root / change.file).read_bytes().count(change.find.encode()))


if __name__ == "__main__":
    unittest.main()
