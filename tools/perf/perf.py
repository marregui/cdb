#!/usr/bin/env python3
"""Compares two builds of the engine by the benchmarks of its packages, and checks the contracts that name them.

Usage: tools/perf/perf.py compare <base> <head> [--folder <folder>] [--only <regex>] [--rounds <n>]
                                  [--threshold <share>] [--since <commit>] [--json <file>]
       tools/perf/perf.py names [--folder <folder>]

The folder is the one `./gradlew :bench:benchFolder` fills, bench/build/perf unless given. A build is a jar of the
engine, or a commit, whose jar is then built in build/perf/<commit>.

compare runs every benchmark of the module bench in rounds. In a round the two engines take turns, each in a new JVM,
and the one that starts changes from round to round, so that what the machine does meanwhile meets both. Judged is the
ratio head/base of each round: a benchmark is slower when the median ratio is over the threshold and at most one round
says otherwise. A slower one is run again, and is reported as slower only when the second run agrees. Files are written
to memory: /dev/shm, or on macOS a RAM disk that is there while the command runs.

A commit accepts a slowdown with a line of its message, `Slower: <benchmark> <ratio> <reason>`, the benchmark as the
table names it. With --since, the lines of the commits after that one, up to the head, count: a benchmark they name may
be slower up to the ratio, or up to the product when several name it. A line without this form accepts nothing, and is
named on stderr.

names checks that the CONTRACT.md of a package names every benchmark of the package, and none that does not exist.

Exit codes: 0 nothing is misnamed, or slower without being accepted, 1 something is, 2 a build or a benchmark
failed or an argument is wrong.
"""

import argparse
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
from collections import defaultdict
from collections.abc import Callable, Iterator, Mapping, Sequence
from contextlib import contextmanager
from dataclasses import dataclass
from functools import partial
from pathlib import Path
from statistics import median

CHECKOUT = Path(__file__).resolve().parents[2]
SOURCES = "engine/src/main/java"
BENCHMARK = re.compile(r"`(\w+Benchmark\.\w+)`")
# what every package's name starts with, left out of the table
PACKAGE = re.compile(r"^dev\.marregui\.cdb\.")
SLOWER = re.compile(r"^Slower:(.*)$", re.MULTILINE)
ACCEPTED = re.compile(r"\s*(\S+Benchmark\.\w+)\s+(\d+(?:\.\d+)?)\s+\S.*")
ROUNDS = 5
THRESHOLD = 0.10
# a run of one benchmark ends within 20 s, and the build of an engine within two minutes: ten minutes are a hang
TIMEOUT_SECONDS = 600
# 512 MB in blocks of 512 bytes, for logs of less than 1 MB; macOS takes the memory only as it is written
RAM_DISK_BLOCKS = 1_048_576

Measure = Callable[[Path, str], Mapping[str, float]]


class PerfError(Exception):
    """A build or a benchmark failed, or an argument names nothing."""


@dataclass(frozen=True, slots=True)
class Result:
    """One benchmark with one set of parameters: its time in each round, in nanoseconds; no base when it is new."""

    name: str
    base: tuple[float, ...]
    head: tuple[float, ...]

    @property
    def ratios(self) -> list[float]:
        """The ratio head/base of each round; empty when the base does not have the benchmark."""
        return [head / base for base, head in zip(self.base, self.head, strict=True)] if self.base else []

    def slower(self, threshold: float) -> bool:
        """Whether the median ratio is over the threshold, and at most one round says otherwise."""
        ratios = self.ratios
        return bool(ratios) and median(ratios) > 1 + threshold and sum(ratio <= 1 for ratio in ratios) <= 1


class Runner:
    """Runs the benchmarks of a folder with the engine it is given, each in a JVM of its own."""

    def __init__(self, folder: Path, work: Path) -> None:
        self.folder = folder
        # the JVM looks its own host's name up before it measures, and macOS takes 5 s to answer
        hosts = work / "hosts"
        hosts.write_text(f"127.0.0.1 {socket.gethostname()}\n", encoding="utf-8")
        self.fork_options = f"-Djdk.net.hosts.file={hosts}"
        self.report = work / "jmh.json"

    def names(self, engine: Path) -> list[str]:
        """Every benchmark of the folder, by its full name."""
        return [line for line in self._jmh(engine, "-l").splitlines() if line.startswith("dev.marregui.")]

    def measure(self, files: Path, head: Path, engine: Path, name: str) -> dict[str, float]:
        """The mean time of the benchmark for each set of its parameters, without those that fail on the engine.

        PerfError when one fails and the engine is `head`: the base may lack what a new benchmark calls.
        """
        self.report.unlink(missing_ok=True)
        self._jmh(engine, f"^{re.escape(name)}$", "-rf", "json", "-rff", str(self.report),
                  "-foe", str(engine == head).lower(),
                  "-jvmArgsAppend", f"{self.fork_options} -Djava.io.tmpdir={files}")
        if not self.report.is_file() or not self.report.stat().st_size:
            return {}
        return times(json.loads(self.report.read_text(encoding="utf-8")))

    def _jmh(self, engine: Path, *arguments: str) -> str:
        return run(["java", "-cp", f"{engine}:{self.folder / 'lib'}/*", "org.openjdk.jmh.Main", *arguments],
                   self.folder)


def run(command: Sequence[str], folder: Path) -> str:
    """What the command prints; PerfError with the end of its output when it fails or hangs."""
    # in a session of its own, so that a timeout ends the JVMs it started too
    with subprocess.Popen(command, cwd=folder, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                          encoding="utf-8", errors="replace", start_new_session=True) as child:
        try:
            output, errors = child.communicate(timeout=TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired as e:
            os.killpg(child.pid, signal.SIGKILL)
            raise PerfError(f"{' '.join(command)} did not end in {TIMEOUT_SECONDS} s") from e
        except BaseException:
            os.killpg(child.pid, signal.SIGKILL)
            raise
    if child.returncode:
        raise PerfError(f"{' '.join(command)} failed:\n{(output + errors)[-2000:]}")
    return output


@contextmanager
def memory_folder(work: Path) -> Iterator[Path]:
    """A folder whose files are in memory: on a disk of macOS one benchmark's times went from 78 to 284 ns a row."""
    if sys.platform != "darwin":
        with tempfile.TemporaryDirectory(prefix="cdb-perf", dir="/dev/shm") as folder:
            yield Path(folder)
        return
    device = run(["hdiutil", "attach", "-nomount", f"ram://{RAM_DISK_BLOCKS}"], work).strip()
    try:
        name = f"cdb-perf-{os.getpid()}"
        run(["diskutil", "quiet", "eraseVolume", "APFS", name, device], work)
        yield Path("/Volumes") / name
    finally:
        run(["hdiutil", "detach", "-force", device], work)


def times(report: Sequence[Mapping]) -> dict[str, float]:
    """The times of a report of JMH, by the full name and the values of the parameters."""
    found = {}
    for entry in report:
        parameters = ", ".join(f"{key}={value}" for key, value in entry.get("params", {}).items())
        found[f"{entry['benchmark']} {parameters}".strip()] = entry["primaryMetric"]["score"]
    return found


def compare(measure: Measure, base: Path, head: Path, names: Sequence[str], rounds: int) -> list[Result]:
    """The times of every benchmark on both engines; PerfError when one fails on the head, or on the base at times."""
    found = defaultdict(lambda: {base: [], head: []})
    for turn in range(rounds):
        for name in names:
            for engine in (base, head) if turn % 2 == 0 else (head, base):
                for key, nanos in measure(engine, name).items():
                    found[key][engine].append(nanos)
        print(f"round {turn + 1} of {rounds} is done", file=sys.stderr, flush=True)
    # a benchmark that the base lacks altogether is new; any other gap is a failure
    failed = [name for name, by in found.items() if len(by[head]) != rounds or len(by[base]) not in {0, rounds}]
    failed += [name for name in names if not any(key.split(" ")[0] == name for key in found)]
    if failed:
        raise PerfError(f"failed in some round: {', '.join(sorted(failed))}")
    return [Result(name, tuple(by[base]), tuple(by[head])) for name, by in sorted(found.items())]


def confirmed(measure: Measure, base: Path, head: Path, results: Sequence[Result], names: Sequence[str],
              threshold: float) -> dict[str, Result]:
    """The second run of the results that are slower, by name, without those it does not confirm."""
    suspects = {result.name: len(result.head) for result in results if result.slower(threshold)}
    methods = {name.split(" ")[0] for name in suspects}
    again = [name for name in names if name in methods]
    if not again:
        return {}
    return {result.name: result for result in compare(measure, base, head, again, max(suspects.values()))
            if result.name in suspects and result.slower(threshold)}


def accepted(messages: str) -> dict[str, float]:
    """The ratio up to which each benchmark may be slower, by the name the table gives it, from messages of commits.

    Several for one benchmark multiply, as each was accepted on top of the one before.
    """
    found = {}
    for line in SLOWER.findall(messages):
        match = ACCEPTED.fullmatch(line)
        if not match:
            print(f"accepts nothing, not `Slower: <benchmark> <ratio> <reason>`: Slower:{line}", file=sys.stderr)
            continue
        found[match[1]] = float(match[2]) * found.get(match[1], 1.0)
    return found


def refused(slower: Mapping[str, Result], limits: Mapping[str, float]) -> list[str]:
    """The names of the slower results that no limit accepts."""
    return [name for name, again in slower.items()
            if median(again.ratios) > limits.get(PACKAGE.sub("", name).split(" ")[0], 0.0)]


def table(results: Sequence[Result], slower: Mapping[str, Result], wrong: Sequence[str]) -> str:
    """The results as a Markdown table, those of `slower` with the ratio of their second run, accepted or in `wrong`."""
    lines = ["| Benchmark | Base, ns | Head, ns | Ratio | Rounds from, to | |", "|---|---:|---:|---:|---|---|"]
    for result in results:
        name = PACKAGE.sub("", result.name)
        head = f"{median(result.head):,.1f}"
        ratios = result.ratios
        if not ratios:
            lines.append(f"| {name} | | {head} | | | new |")
            continue
        again = slower.get(result.name)
        verdict = f"{median(again.ratios):.3f} when run again" if again else ""
        if again:
            verdict = f"**slower**, {verdict}" if result.name in wrong else f"slower, accepted, {verdict}"
        lines.append(f"| {name} | {median(result.base):,.1f} | {head} | {median(ratios):.3f} "
                     f"| {min(ratios):.3f}, {max(ratios):.3f} | {verdict} |")
    return "\n".join(lines)


def misnamed(benchmarks: Sequence[str], checkout: Path) -> list[str]:
    """What is wrong between the benchmarks, by full name, and the contracts of their packages."""
    by_package = defaultdict(set)
    for benchmark in benchmarks:
        package, owner, method = benchmark.rsplit(".", 2)
        by_package[package].add(f"{owner}.{method}")
    sources = checkout / SOURCES
    for contract in sources.rglob("CONTRACT.md"):
        by_package.setdefault(".".join(contract.parent.relative_to(sources).parts), set())
    wrong = []
    for package, existing in sorted(by_package.items()):
        contract = sources.joinpath(*package.split("."), "CONTRACT.md")
        named = set(BENCHMARK.findall(contract.read_text(encoding="utf-8"))) if contract.is_file() else set()
        wrong += [f"{package}: {name} is not in its CONTRACT.md" for name in sorted(existing - named)]
        wrong += [f"{package}: its CONTRACT.md names {name}, which does not exist" for name in sorted(named - existing)]
    return wrong


def engine_jar(build: str, checkout: Path) -> Path:
    """The jar itself, or the one of the commit, built from the commit's files in a folder of its own."""
    if build.endswith(".jar"):
        jar = Path(build).resolve()
        if not jar.is_file():
            raise PerfError(f"no such jar: {jar}")
        return jar
    commit = run(["git", "rev-parse", "--verify", f"{build}^{{commit}}"], checkout).strip()
    folder = checkout / "build/perf" / commit
    jar = folder / "engine/build/libs/cdb-engine-perf.jar"
    if not jar.is_file():
        folder.mkdir(parents=True, exist_ok=True)
        files = folder / "files.tar"
        run(["git", "archive", "--output", str(files), commit], checkout)
        run(["tar", "-xf", str(files)], folder)
        files.unlink()
        run(["./gradlew", "--quiet", ":engine:jar", "-Pversion=perf"], folder)
    return jar


def compare_builds(arguments: argparse.Namespace, runner: Runner, work: Path) -> int:
    """Compares the two builds, prints the table and writes the times when asked; 1 when one is slower, not accepted."""
    # copies, so that a build compared with itself still has two sides, and a build meanwhile changes neither
    base = Path(shutil.copy(engine_jar(arguments.base, CHECKOUT), work / "base.jar"))
    head = Path(shutil.copy(engine_jar(arguments.head, CHECKOUT), work / "head.jar"))
    names = [name for name in runner.names(head) if re.search(arguments.only, name)]
    if not names:
        raise PerfError(f"no benchmark matches {arguments.only}")
    # a jar says nothing of its commit, and is then the checkout's
    until = "HEAD" if arguments.head.endswith(".jar") else arguments.head
    messages = run(["git", "log", "--format=%B", f"{arguments.since}..{until}"], CHECKOUT) if arguments.since else ""
    limits = accepted(messages)
    with memory_folder(work) as files:
        measure = partial(runner.measure, files, head)
        results = compare(measure, base, head, names, arguments.rounds)
        slower = confirmed(measure, base, head, results, names, arguments.threshold)
    wrong = refused(slower, limits)
    print(table(results, slower, wrong))
    if arguments.json:
        rows = [{"name": result.name, "base": result.base, "head": result.head, "slower": result.name in slower,
                 "refused": result.name in wrong}
                for result in results]
        arguments.json.write_text(json.dumps(rows, indent=1) + "\n", encoding="utf-8")
    return 1 if wrong else 0


def positive(text: str) -> int:
    """The whole number, 1 or more, that an argument gives."""
    number = int(text)
    if number < 1:
        raise argparse.ArgumentTypeError(f"{text} is less than 1")
    return number


def check_names(runner: Runner) -> int:
    """Prints what is wrong between the benchmarks and the contracts; 1 when something is."""
    wrong = misnamed(runner.names(runner.folder / "engine.jar"), CHECKOUT)
    print("\n".join(wrong) or "every contract names its benchmarks")
    return 1 if wrong else 0


def main(argv: Sequence[str] | None = None) -> int:
    """Runs the command line; the exit codes are the module's."""
    parser = argparse.ArgumentParser(description="Compares two builds of the engine by the benchmarks of its packages.")
    commands = parser.add_subparsers(dest="command", required=True)
    comparison = commands.add_parser("compare", help="run the benchmarks on two builds, in turn")
    comparison.add_argument("base", help="the build to compare with: a jar of the engine, or a commit")
    comparison.add_argument("head", help="the build that is judged: a jar of the engine, or a commit")
    comparison.add_argument("--only", default="", help="only the benchmarks whose full name this expression finds")
    comparison.add_argument("--rounds", type=positive, default=ROUNDS,
                            help="how many times each runs (default %(default)s)")
    comparison.add_argument("--threshold", type=float, default=THRESHOLD,
                            help="the share by which a slower one is slower (default %(default)s)")
    comparison.add_argument("--since", help="accept what the commits after this one accept in their messages")
    comparison.add_argument("--json", type=Path, help="a file for the times of every round")
    names = commands.add_parser("names", help="check that the contracts name the benchmarks")
    for command in (comparison, names):
        command.add_argument("--folder", type=Path, default=CHECKOUT / "bench/build/perf",
                             help="what ./gradlew :bench:benchFolder filled")
    arguments = parser.parse_args(argv)
    folder = arguments.folder.resolve()
    if not (folder / "engine.jar").is_file():
        print(f"no benchmarks in {folder}: run ./gradlew :bench:benchFolder first", file=sys.stderr)
        return 2
    for ending in (signal.SIGTERM, signal.SIGHUP):
        # as an exception, so that the RAM disk, the folder and the JVM go too
        signal.signal(ending, lambda number, _: sys.exit(128 + number))
    try:
        with tempfile.TemporaryDirectory(prefix="cdb-perf") as temporary:
            work = Path(temporary)
            runner = Runner(folder, work)
            return check_names(runner) if arguments.command == "names" else compare_builds(arguments, runner, work)
    except (PerfError, OSError, re.error) as e:
        print(e, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
