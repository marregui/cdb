"""Changes one piece of the sources at a time and says which tests notice.

Usage: python3 tools/mutate/mutate.py <mutants.toml> --work <folder> [--jobs N] [--timeout SECONDS] [--json FILE]
       [--gradle COMMAND] [--keep] [--root FOLDER]

The checkout is copied into the --work folder and is itself never written. The tests of all mutants run first without a
mutant and must pass. Then each mutant is applied in a copy, its tests run, and the file is put back; the tests that
failed run again without the mutant, and those that fail then too do not count. README.md beside this file has the
format of the mutants file.

Reads: the mutants file, the checkout, the JUnit XML that Gradle writes in the copies.
Writes: the --work folder, removed at the end unless --keep is given, and the --json file, anew after each mutant.
Exit: 0 every mutant was caught or did not compile; 1 one survived, ran out of time or failed flaky tests only; 2 a
usage error, a mutants file that cannot be used, a mutant that could not be tried, or tests that fail without a mutant;
130 interrupted. A run that ends early prints the rows it has.
"""

import argparse
import contextlib
import hashlib
import json
import math
import os
import re
import shlex
import shutil
import signal
import subprocess
import sys
import threading
import time
import tomllib
import xml.etree.ElementTree as ET
from collections.abc import Callable, Iterable, Iterator, Mapping, Sequence
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from dataclasses import asdict, dataclass
from enum import StrEnum
from pathlib import Path, PurePosixPath

DEFAULT_TIMEOUT_SECONDS = 600.0
COPY_TIMEOUT_SECONDS = 600
POLL_SECONDS = 0.5
# a wrapper around Gradle may itself need some seconds to stop it
STOP_GRACE_SECONDS = 15
DETAIL_LINES = 5
# .gradle holds absolute paths of the checkout, without it Gradle builds build anew, and no build reads .git
NOT_COPIED = frozenset((".git", ".gradle", "build"))
KEYS = frozenset(("id", "file", "find", "replace", "tests"))
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*")
COMPILE_TASK_FAILED = re.compile(r"Execution failed for task ':(?:\S+:)?compile\w*Java'")
COMPILATION_FAILED = "Compilation failed"
# a test's name as test_name gives it, when it tells the method: p.ATest.adds(), p.ATest.counts [1] 7
WITH_METHOD = re.compile(r"([\w$.]+\.\w+)(?:\([^()]*\)| \[.*)", re.DOTALL)
CLASS_OF_TEST = re.compile(r"[\w$.]+(?=\.)")


class MutateError(Exception):
    """The run cannot go on; the message says why."""


class Interrupted(Exception):
    """The run was told to stop while Gradle was running."""


class Outcome(StrEnum):
    """What became of a mutant."""

    CAUGHT = "caught"
    SURVIVED = "survived"
    FLAKY = "flaky"
    NO_COMPILE = "no-compile"
    TIMEOUT = "timeout"
    ERROR = "error"


@dataclass(frozen=True, slots=True)
class Mutant:
    """One change to one file, and the patterns of the tests that should notice it."""

    id: str
    file: str
    find: str
    replace: str
    tests: tuple[str, ...]

    @property
    def module(self) -> str:
        """The folder of the Gradle module that holds the file; empty for the root project."""
        parts = PurePosixPath(self.file).parts
        return "/".join(parts[: parts.index("src")])


@dataclass(frozen=True, slots=True)
class Verdict:
    """What a run of tests showed: the tests that failed, or the reason of an error."""

    outcome: Outcome
    tests: tuple[str, ...] = ()
    detail: str = ""


@dataclass(frozen=True, slots=True)
class Row:
    """A line of the result."""

    id: str
    file: str
    outcome: Outcome
    seconds: float
    tests: tuple[str, ...]
    detail: str


@dataclass(frozen=True, slots=True)
class Gradle:
    """How Gradle is started, for how long it may run, and the event that stops it early."""

    command: str
    timeout: float
    stop: threading.Event

    def run(self, copy: Path, arguments: Iterable[str], log: Path) -> int | None:
        """
        Gradle's exit code, or None when the time ran out; its output goes to log. Raises MutateError when it cannot
        be started, and Interrupted when the stop event is set.
        """
        words = [word.replace("{copy}", str(copy)) for word in shlex.split(self.command)]
        deadline = time.monotonic() + self.timeout
        # a file and not a pipe: a Gradle daemon keeps the output open after its client has ended
        with log.open("wb") as out:
            try:
                child = subprocess.Popen([*words, "--no-watch-fs", *arguments], cwd=copy, stdin=subprocess.DEVNULL,
                                         stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
            except OSError as e:
                raise MutateError(f"cannot start {words[0]}: {e}") from e
            try:
                while True:
                    with contextlib.suppress(subprocess.TimeoutExpired):
                        return child.wait(POLL_SECONDS)
                    if self.stop.is_set():
                        raise Interrupted
                    if time.monotonic() >= deadline:
                        return None
            finally:
                if child.returncode is None:
                    end_group(child)


def end_group(child: subprocess.Popen[bytes]) -> None:
    """Ends the child and its process group: asked first, killed after STOP_GRACE_SECONDS."""
    # a group whose processes have all ended is gone, or refuses the signal on macOS
    gone = (ProcessLookupError, PermissionError)
    with contextlib.suppress(*gone):
        os.killpg(child.pid, signal.SIGTERM)
    with contextlib.suppress(subprocess.TimeoutExpired):
        child.wait(STOP_GRACE_SECONDS)
    with contextlib.suppress(*gone):
        os.killpg(child.pid, signal.SIGKILL)
    child.wait()


def read_mutants(path: Path) -> list[Mutant]:
    """The mutants of a TOML file, in its order. Raises MutateError when one of them is not well formed."""
    try:
        document = tomllib.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        raise MutateError(f"{path}: {e}") from e
    tables = document.get("mutant")
    if document.keys() != {"mutant"} or not isinstance(tables, list) or not tables:
        raise MutateError(f"{path}: must hold [[mutant]] tables and nothing else")
    mutants: dict[str, Mutant] = {}
    for number, table in enumerate(tables, 1):
        try:
            mutant = to_mutant(table)
        except MutateError as e:
            raise MutateError(f"{path}: mutant {number}: {e}") from e
        if mutant.id in mutants:
            raise MutateError(f"{path}: mutant {number}: the id {mutant.id} is taken")
        mutants[mutant.id] = mutant
    return list(mutants.values())


def to_mutant(table: object) -> Mutant:
    """The mutant a TOML table describes. Raises MutateError with what is wrong with it."""
    if not isinstance(table, dict) or table.keys() != KEYS:
        raise MutateError(f"must have the keys {', '.join(sorted(KEYS))} and no other")
    texts = {key: table[key] for key in KEYS - {"tests"}}
    if not all(isinstance(text, str) for text in texts.values()):
        raise MutateError("id, file, find and replace must be strings")
    tests = table["tests"]
    if not isinstance(tests, list) or not tests or not all(isinstance(test, str) and test for test in tests):
        raise MutateError("tests must be a list of patterns, at least one")
    mutant = Mutant(**texts, tests=tuple(tests))
    if not ID.fullmatch(mutant.id):
        raise MutateError(f"the id {mutant.id!r} may hold letters, digits, '.', '_' and '-' only")
    parts = PurePosixPath(mutant.file).parts
    if mutant.file.startswith("/") or ".." in parts or "src" not in parts:
        raise MutateError(f"the file {mutant.file!r} must be a path from the checkout's root, under a module's src")
    if not mutant.find or mutant.find == mutant.replace:
        raise MutateError("find must not be empty, nor equal to replace")
    return mutant


@contextlib.contextmanager
def applied(mutant: Mutant, copy: Path) -> Iterator[None]:
    """
    Holds the mutant in the copy, and puts the file back at the end. Raises ValueError, with the file untouched, when
    the mutant does not apply, and MutateError when the file is not as it was afterwards.
    """
    path = copy / mutant.file
    if not path.is_file():
        raise ValueError(f"no file {mutant.file}")
    if not path.resolve().is_relative_to(copy.resolve()):
        raise ValueError(f"{mutant.file} is a link out of the checkout")
    # bytes, so that the line ends stay as they are
    original = path.read_bytes()
    checksum = hashlib.sha256(original).digest()
    find = mutant.find.encode()
    # bytes.count skips a match that overlaps the one before
    first = original.find(find)
    if first < 0:
        raise ValueError("the text to find does not occur")
    if original.find(find, first + 1) >= 0:
        raise ValueError("the text to find occurs more than once")
    try:
        path.write_bytes(original.replace(find, mutant.replace.encode()))
        yield
    finally:
        path.write_bytes(original)
        if hashlib.sha256(path.read_bytes()).digest() != checksum:
            raise MutateError(f"{path} was not restored")


def copy_tree(source: Path, target: Path) -> Path:
    """
    Copies the checkout source to target, which must not exist, as clones where the file system has them. What
    NOT_COPIED names is left out of the checkout's folder and of its modules'.
    """
    target.mkdir()
    entries: list[str] = []
    for entry in sorted(source.iterdir()):
        if entry.name in NOT_COPIED:
            continue
        if (entry / "build").is_dir() and not entry.is_symlink():
            # a clone too takes its time for every file, and more than half of a built module's are in build
            copy_tree(entry, target / entry.name)
        else:
            entries.append(str(entry))
    if not entries:
        return target
    flags = "-Rc" if sys.platform == "darwin" else "-a"
    done = subprocess.run(["cp", flags, *entries, str(target)], check=False, timeout=COPY_TIMEOUT_SECONDS,
                          capture_output=True, text=True, encoding="utf-8", errors="replace")
    if done.returncode != 0:
        raise MutateError(f"cannot copy {source} to {target}: {done.stderr.strip()}")
    return target


def run_tests(gradle: Gradle, copy: Path, patterns_by_module: Mapping[str, Iterable[str]], log: Path,
              options: Sequence[str] = ()) -> Verdict:
    """
    Runs the tests of the patterns in the copy as it is, with the options for each test task: SURVIVED means that some
    ran and all passed.
    """
    arguments: list[str] = []
    results: list[Path] = []
    for module, patterns in patterns_by_module.items():
        arguments.append(":".join(("", *PurePosixPath(module).parts, "test")))
        arguments.extend(options)
        arguments.extend(word for pattern in patterns for word in ("--tests", pattern))
        folder = copy / module / "build" / "test-results" / "test"
        # what an earlier run left would be read as this one's
        shutil.rmtree(folder, ignore_errors=True)
        if folder.exists():
            raise MutateError(f"cannot remove {folder}")
        results.append(folder)
    code = gradle.run(copy, arguments, log)
    if code is None:
        return Verdict(Outcome.TIMEOUT, detail=f"no end after {gradle.timeout:g} s")
    try:
        ran, failed = read_results(results)
    except ET.ParseError as e:
        return Verdict(Outcome.ERROR, detail=f"a test result cannot be read: {e}")
    if failed:
        return Verdict(Outcome.CAUGHT, failed)
    if code == 0:
        return Verdict(Outcome.SURVIVED) if ran else Verdict(Outcome.ERROR, detail="no test ran")
    output = log.read_text(encoding="utf-8", errors="replace")
    if COMPILE_TASK_FAILED.search(output) and COMPILATION_FAILED in output:
        return Verdict(Outcome.NO_COMPILE)
    return Verdict(Outcome.ERROR, detail=f"Gradle ended with {code} and no failed test: {reason(output)}")


def read_results(folders: Iterable[Path]) -> tuple[int, tuple[str, ...]]:
    """How many tests ran, those skipped left out, and the names of those that failed, sorted."""
    ran = 0
    failed: set[str] = set()
    for path in (path for folder in folders for path in folder.glob("TEST-*.xml")):
        for case in ET.parse(path).getroot().iter("testcase"):
            if case.find("skipped") is not None:
                continue
            ran += 1
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                failed.add(test_name(case.get("classname", ""), case.get("name", ""), problem.text or ""))
    return ran, tuple(sorted(failed))


def test_name(class_name: str, name: str, trace: str) -> str:
    """The test's class and name; a case of a parameterized test has its method, read from the stack trace, too."""
    if name.startswith("["):
        # Gradle names such a case by its number and arguments only; the outermost frame of the class is the test
        methods = re.findall(rf"{re.escape(class_name)}\.(\w+)\(", trace)
        if methods:
            return f"{class_name}.{methods[-1]} {name}"
    return f"{class_name}.{name}"


def pattern_of(test: str) -> str:
    """The --tests pattern that runs the test of this name: its method, or its class when the name does not tell it."""
    if with_method := WITH_METHOD.fullmatch(test):
        return with_method[1]
    class_name = CLASS_OF_TEST.match(test)
    return class_name[0] if class_name else test


def reason(output: str) -> str:
    """What Gradle says went wrong, or the end of its output, on one line."""
    _, found, after = output.partition("* What went wrong:")
    lines = [line.strip() for line in (after if found else output).splitlines() if line.strip()]
    return " ".join(lines[:DETAIL_LINES] if found else lines[-DETAIL_LINES:])


def without_flaky(verdict: Verdict, module: str, gradle: Gradle, copy: Path, log: Path) -> Verdict:
    """
    What a mutant's CAUGHT verdict is worth once its failing tests have run again in the copy without the mutant: CAUGHT
    by those that do not fail then, FLAKY when all of them do, TIMEOUT or ERROR when that run does not tell.
    """
    patterns = dict.fromkeys(pattern_of(test) for test in verdict.tests)
    # --rerun, as Gradle's build cache would answer with an earlier pass
    again = run_tests(gradle, copy, {module: patterns}, log, ("--rerun",))
    if again.outcome is Outcome.SURVIVED:
        return verdict
    if again.outcome is Outcome.CAUGHT:
        flaky = frozenset(again.tests)
        steady = tuple(test for test in verdict.tests if test not in flaky)
        return Verdict(Outcome.CAUGHT, steady) if steady else Verdict(Outcome.FLAKY, verdict.tests)
    outcome = Outcome.TIMEOUT if again.outcome is Outcome.TIMEOUT else Outcome.ERROR
    return Verdict(outcome, detail=f"the failing tests, run again without the mutant: {again.detail or again.outcome}")


def try_mutant(mutant: Mutant, gradle: Gradle, copy: Path, log: Path) -> Row:
    """Runs the mutant's tests with the mutant applied in the copy, and those that fail once more without it."""
    start = time.monotonic()
    try:
        with applied(mutant, copy):
            verdict = run_tests(gradle, copy, {mutant.module: mutant.tests}, log)
        if verdict.outcome is Outcome.CAUGHT:
            # no id starts with '_'
            verdict = without_flaky(verdict, mutant.module, gradle, copy, log.with_name(f"_again-{log.name}"))
    except ValueError as e:
        verdict = Verdict(Outcome.ERROR, detail=str(e))
    seconds = round(time.monotonic() - start, 1)
    return Row(mutant.id, mutant.file, verdict.outcome, seconds, verdict.tests, verdict.detail)


def check_baseline(mutants: Iterable[Mutant], gradle: Gradle, copy: Path, log: Path) -> None:
    """Raises MutateError unless the tests of all the mutants pass in the copy as it is."""
    patterns_by_module: dict[str, dict[str, None]] = {}
    for mutant in mutants:
        patterns_by_module.setdefault(mutant.module, {}).update(dict.fromkeys(mutant.tests))
    verdict = run_tests(gradle, copy, patterns_by_module, log)
    if verdict.outcome is Outcome.CAUGHT:
        raise MutateError("\n  ".join(("these tests fail without a mutant:", *verdict.tests)))
    if verdict.outcome is not Outcome.SURVIVED:
        raise MutateError(f"the tests do not run without a mutant: {verdict.outcome} {verdict.detail}".rstrip())


def try_all(mutants: Sequence[Mutant], gradle: Gradle, root: Path, work: Path, jobs: int,
            record: Callable[[Row], None]) -> None:
    """
    Tries the mutants, in as many copies at once as jobs says. Each row goes to record as its mutant ends, on the
    caller's thread; a run that ends early can hand it one of them twice.
    """
    logs = work / "logs"
    logs.mkdir()
    # every copy is made from this one, so that an edit of the checkout during the run reaches none
    pristine = copy_tree(root, work / "pristine")
    first = copy_tree(pristine, work / "copy-1")
    progress("running the tests without a mutant")
    start = time.monotonic()
    check_baseline(mutants, gradle, first, logs / "_baseline.log")
    progress(f"they pass, in {time.monotonic() - start:.1f} s")
    workers = min(jobs, len(mutants))
    copies = [first, *(copy_tree(pristine, work / f"copy-{number}") for number in range(2, workers + 1))]
    waiting = iter(mutants)
    copy_by_run: dict[Future[Row], Path] = {}

    def start_next(copy: Path) -> None:
        if mutant := next(waiting, None):
            copy_by_run[pool.submit(try_mutant, mutant, gradle, copy, logs / f"{mutant.id}.log")] = copy

    with ThreadPoolExecutor(workers) as pool:
        try:
            for copy in copies:
                start_next(copy)
            while copy_by_run:
                for run in wait(copy_by_run, return_when=FIRST_COMPLETED).done:
                    row = run.result()
                    record(row)
                    # only now, as an interrupt before this has the row recorded below
                    copy = copy_by_run.pop(run)
                    progress(f"{row.id}: {row.outcome} in {row.seconds} s")
                    if row.outcome is Outcome.TIMEOUT:
                        # the Gradle daemon may still be ending the tests in the old one
                        copy = copy_tree(pristine, work / f"copy-after-{row.id}")
                    start_next(copy)
        except BaseException as raised:
            # the runs wait for Gradle, which this ends
            gradle.stop.set()
            for run in wait(copy_by_run).done:
                failure = run.exception()
                if failure is None:
                    record(run.result())
                elif failure is not raised and not isinstance(failure, Interrupted):
                    progress(f"another run failed too: {failure}")
            raise


def table(rows: Iterable[Row]) -> str:
    """The rows as aligned text; a mutant that several tests failed for has a line for each."""
    lines = [("mutant", "outcome", "seconds", "failing tests, or what went wrong")]
    for row in rows:
        first, *others = row.tests or (row.detail,)
        lines.append((row.id, row.outcome.value, f"{row.seconds:.1f}", first))
        lines.extend(("", "", "", other) for other in others)
    widths = [max(len(line[column]) for line in lines) for column in range(3)]
    return "\n".join(f"{name:<{widths[0]}}  {outcome:<{widths[1]}}  {seconds:>{widths[2]}}  {text}".rstrip()
                     for name, outcome, seconds, text in lines)


def exit_code(rows: Iterable[Row]) -> int:
    """2 when a mutant could not be tried, else 1 when one survived, ran out of time or is flaky, else 0."""
    outcomes = {row.outcome for row in rows}
    if Outcome.ERROR in outcomes:
        return 2
    return 1 if outcomes & {Outcome.SURVIVED, Outcome.TIMEOUT, Outcome.FLAKY} else 0


def write_json(path: Path, rows: Iterable[Row]) -> None:
    """Writes the rows to path, replacing it in one step."""
    partial = path.with_name(f"{path.name}.{os.getpid()}.tmp")
    partial.write_text(json.dumps({"mutants": [asdict(row) for row in rows]}, indent=2) + "\n", encoding="utf-8")
    partial.replace(path)


def progress(message: str) -> None:
    """Prints the message on stderr."""
    print(f"mutate: {message}", file=sys.stderr, flush=True)


def check_work(work: Path, root: Path) -> None:
    """Raises MutateError unless work is outside the checkout and new or empty, as it is removed at the end."""
    # samefile, as a path may spell the checkout in another case on macOS
    if any(folder.exists() and folder.samefile(root) for folder in (work, *work.parents)):
        raise MutateError(f"--work {work} is inside the checkout {root}")
    if work.exists() and (not work.is_dir() or any(work.iterdir())):
        raise MutateError(f"--work {work} exists and is not an empty folder")


def remove(work: Path) -> None:
    """Removes the work folder; says so on stderr when something is left."""
    # a daemon that is ending a build may still write
    for _ in range(3):
        shutil.rmtree(work, ignore_errors=True)
        if not work.exists():
            return
        time.sleep(1)
    progress(f"cannot remove all of {work}")


def positive(text: str) -> float:
    """The number of seconds in text, more than zero and finite."""
    seconds = float(text)
    if not 0 < seconds < math.inf:
        raise ValueError(text)
    return seconds


def count(text: str) -> int:
    """The whole number in text, one or more."""
    number = int(text)
    if number < 1:
        raise ValueError(text)
    return number


def arguments_of(argv: Sequence[str] | None) -> argparse.Namespace:
    """The command line's arguments; ends the process with 2 when they are wrong."""
    parser = argparse.ArgumentParser(description="Applies mutants to copies of the checkout, one at a time, and "
                                                 "reports which tests catch each of them.")
    parser.add_argument("mutants", type=Path, help="the TOML file of the mutants")
    parser.add_argument("--work", type=Path, required=True,
                        help="the folder for the copies, outside the checkout, new or empty")
    parser.add_argument("--jobs", type=count, default=1, help="mutants tried at once, each in a copy (default 1)")
    parser.add_argument("--timeout", type=positive, default=DEFAULT_TIMEOUT_SECONDS,
                        help="seconds each Gradle run may take, the one without a mutant too (default 600)")
    parser.add_argument("--json", type=Path, help="a file to write the result to as JSON, anew after each mutant")
    parser.add_argument("--gradle", default="./gradlew",
                        help="the command that starts Gradle, run in the copy; {copy} in it stands for the copy's "
                             "path (default ./gradlew)")
    parser.add_argument("--keep", action="store_true", help="leave the --work folder, with Gradle's output in logs/")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2],
                        help="the checkout (default the one that holds this file)")
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    """Runs the tool and returns its exit code."""
    options = arguments_of(argv)
    root = options.root.resolve()
    work = options.work.resolve()
    try:
        mutants = read_mutants(options.mutants)
        if not root.is_dir():
            raise MutateError(f"--root {root} is not a folder")
        if options.json and not options.json.absolute().parent.is_dir():
            raise MutateError(f"--json {options.json}: no such folder")
        try:
            words = shlex.split(options.gradle)
        except ValueError as e:
            raise MutateError(f"--gradle {options.gradle}: {e}") from e
        if not words:
            raise MutateError("--gradle is empty")
        check_work(work, root)
    except MutateError as e:
        progress(str(e))
        return 2
    gradle = Gradle(options.gradle, options.timeout, threading.Event())
    row_by_id: dict[str, Row] = {}

    def rows() -> list[Row]:
        return [row_by_id[mutant.id] for mutant in mutants if mutant.id in row_by_id]

    def record(row: Row) -> None:
        row_by_id[row.id] = row
        if options.json:
            write_json(options.json, rows())

    # a plain kill must stop Gradle and remove the copies too
    earlier = signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        work.mkdir(parents=True, exist_ok=True)
        try:
            try_all(mutants, gradle, root, work, options.jobs, record)
        finally:
            if row_by_id:
                # at once, as removing the copies takes a while
                print(table(rows()), flush=True)
        return exit_code(rows())
    except (MutateError, OSError, subprocess.TimeoutExpired) as e:
        progress(str(e))
        return 2
    except KeyboardInterrupt:
        progress("interrupted")
        return 130
    finally:
        if not options.keep:
            remove(work)
        signal.signal(signal.SIGTERM, earlier)


if __name__ == "__main__":
    sys.exit(main())
