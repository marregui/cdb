#!/usr/bin/env python3
"""Checks that the tests cover no package less than config/coverage/packages.txt says.

Usage: tools/coverage/coverage.py <report.xml> [--checkout <folder>] [--write]

The report is the one `./gradlew coverageReport` writes, build/reports/jacoco/coverageReport/coverageReport.xml. Counted
are, by package, the lines no test runs and the branches no test takes, without those of config/coverage/exceptions.txt.
A package that misses more fails, and the lines that are new among the missed are printed. So does a package that only
the report or only packages.txt has. A package that misses less passes, and the number is asked to be lowered. --write
puts today's numbers into packages.txt.

packages.txt holds a line `<package> <lines> <branches>` for each package, and under it a line for each class that
misses something. In a package whose threads race, two runs of the same code do not take the same branches, so its line
may go on with an allowance, `+<lines> +<branches> <reason>`: how much higher each number may be, and where that was
measured. It is set by hand, --write keeps it, and a run that needs it says so. A missed line of code is written as four
digits made of its text and the text before it, so that code that moves is still known; `/2` after the digits says that
two of its branches are missed. They only name the new lines.

An exception takes off no more than its class misses. One that says more is asked to be lowered, and fails nothing.

Exit codes: 0 no package misses more, 1 a package does or is in one of the two alone, 2 a file cannot be read.
"""

import argparse
import os
import sys
import xml.etree.ElementTree as ET
import zlib
from collections import Counter, defaultdict
from collections.abc import Iterable, Iterator, Mapping, Sequence
from dataclasses import dataclass, field
from pathlib import Path

ROOT_PACKAGE = "dev/marregui/cdb"
PACKAGES = "config/coverage/packages.txt"
EXCEPTIONS = "config/coverage/exceptions.txt"
HEADER = (
    "# What the tests miss: a package with its lines and branches, then its classes with the missed lines of each.\n"
    "# Written by tools/coverage/coverage.py --write, and checked by the same script in CI. Lower is better.\n"
    "# An allowance, +<lines> +<branches> <reason>, is set by hand, where threads race and two runs of a tree differ.\n"
)

class InputError(Exception):
    """A file of the check is missing or does not have its form."""


@dataclass(frozen=True, slots=True)
class Missed:
    """A line of code the tests miss: whether whole, and how many of its branches."""

    number: int
    mark: str
    whole: bool
    branches: int


@dataclass(frozen=True, slots=True)
class Count:
    """How many lines and branches are missed, or are left out."""

    lines: int = 0
    branches: int = 0

    def __add__(self, other: "Count") -> "Count":
        return Count(self.lines + other.lines, self.branches + other.branches)

    def __sub__(self, other: "Count") -> "Count":
        return Count(self.lines - other.lines, self.branches - other.branches)

    def over(self, limit: "Count") -> bool:
        """Whether either number is more than its limit."""
        return self.lines > limit.lines or self.branches > limit.branches

    def at_most(self, limit: "Count") -> "Count":
        """Each number, or its limit where that is lower."""
        return Count(min(self.lines, limit.lines), min(self.branches, limit.branches))

    def __str__(self) -> str:
        return f"{self.lines} lines and {self.branches} branches"


@dataclass(slots=True)
class Package:
    """What packages.txt says of a package: its count, and the marks of each class, a whole line under its mark and
    the branches of a line under its mark and a slash. The allowance is how much two runs of the same code differ, with
    the reason."""

    count: Count = Count()
    allowance: Count = Count()
    reason: str = ""
    marks: dict[str, Counter[str]] = field(default_factory=dict)


def count(missed: Iterable[Missed]) -> Count:
    """The sum of the missed lines and branches."""
    total = Count()
    for line in missed:
        total += Count(int(line.whole), line.branches)
    return total


def marks_of(line: Missed) -> Iterator[tuple[str, int]]:
    """The marks of a missed line, each with how often it counts."""
    if line.whole:
        yield line.mark, 1
    if line.branches:
        yield line.mark + "/", line.branches


def marks(source: Sequence[str]) -> list[str]:
    """The mark of every line of a source file: four digits of the line's text and of the text before it."""
    found = []
    before = ""
    for line in source:
        text = line.strip()
        found.append(f"{zlib.crc32(f'{before}\n{text}'.encode()) & 0xffff:04x}")
        before = text or before
    return found


def read_report(report: Path, checkout: Path) -> dict[str, dict[str, list[Missed]]]:
    """The missed lines by package and class file; a package whose every line is covered is there with none."""
    try:
        packages = list(ET.parse(report).getroot().iter("package"))
    except (OSError, ET.ParseError) as e:
        raise InputError(f"cannot read the report {report}: {e}") from e
    if not packages:
        raise InputError(f"the report {report} holds no package")
    missed: dict[str, dict[str, list[Missed]]] = {}
    for package in packages:
        path = package.get("name", "")
        classes = missed.setdefault(short_name(path), {})
        for source in package.iter("sourcefile"):
            lines = [line for line in source.iter("line")
                     if line.get("ci") == "0" or line.get("mb") != "0"]
            if not lines:
                continue
            name = source.get("name", "")
            texts = marks(read_source(checkout, path, name))
            last = max(int(line.get("nr", "0")) for line in lines)
            if last > len(texts):
                raise InputError(f"the report names line {last} of {path}/{name}, which has {len(texts)}: it is of "
                                 "another checkout")
            classes[name] = [Missed(number, texts[number - 1], line.get("ci") == "0", int(line.get("mb", "0")))
                             for line in lines for number in (int(line.get("nr", "0")),)]
    return missed


def short_name(path: str) -> str:
    """The name of a package in the files of config/coverage: without the part all share, `.` for the root."""
    return path.removeprefix(ROOT_PACKAGE).lstrip("/") or "."


def read_file(path: Path) -> str:
    """The text of a file; one that is missing or is not UTF-8 is an InputError."""
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as e:
        raise InputError(f"cannot read {path}: {e}") from e


def read_source(checkout: Path, package: str, name: str) -> list[str]:
    """The lines of a class file, from the module that has it."""
    for path in checkout.glob(f"*/src/main/java/{package}/{name}"):
        return read_file(path).splitlines()
    raise InputError(f"the report names {package}/{name}, which no module has")


def read_packages(path: Path) -> dict[str, Package]:
    """What packages.txt says."""
    packages: dict[str, Package] = {}
    package: Package | None = None
    for where, text in entries(path):
        words = text.split()
        if text.startswith(" ") and package is None:
            raise InputError(f"{where}: the class {words[0]} comes before any package")
        if words[0] in packages and not text.startswith(" "):
            raise InputError(f"{where}: the package {words[0]} is there twice")
        try:
            if package is not None and text.startswith(" "):
                found: Counter[str] = Counter()
                for word in words[1:]:
                    mark, slash, branches = word.partition("/")
                    found[mark + slash] += int(branches) if slash else 1
                package.marks[words[0]] = found
            else:
                package = packages[words[0]] = read_package(text)
        except ValueError as e:
            raise InputError(f"{where}: expected a class, or `<package> <lines> <branches>` alone or with "
                             "`+<lines> +<branches> <reason>`") from e
    return packages


def read_package(text: str) -> Package:
    """What the line of a package says; raises ValueError when it does not have its form."""
    _name, lines, branches, *allowance = text.split(maxsplit=5)
    known = Count(int(lines), int(branches))
    if not allowance:
        return Package(known)
    more_lines, more_branches, reason = allowance
    if not (more_lines.startswith("+") and more_branches.startswith("+")):
        raise ValueError(text)
    return Package(known, Count(int(more_lines), int(more_branches)), reason)


def read_exceptions(path: Path) -> dict[tuple[str, str], Count]:
    """What exceptions.txt leaves out, by package and class file."""
    left_out: dict[tuple[str, str], Count] = defaultdict(Count)
    for where, text in entries(path):
        try:
            name, lines, branches, _reason = text.split(maxsplit=3)
            package, _, file = name.rpartition("/")
            left_out[package or ".", file] += Count(int(lines), int(branches))
        except ValueError as e:
            raise InputError(f"{where}: expected `<package>/<Class.java> <lines> <branches> <reason>`") from e
    return dict(left_out)


def entries(path: Path) -> Iterator[tuple[str, str]]:
    """The lines of a file with their places, without comments and empty ones."""
    for number, line in enumerate(read_file(path).splitlines(), 1):
        if line.strip() and not line.startswith("#"):
            yield f"{path.name}:{number}", line.rstrip()


def counts(missed: Mapping[str, Mapping[str, list[Missed]]],
           left_out: Mapping[tuple[str, str], Count]) -> dict[str, Count]:
    """What each package misses, without what is left out: of a class, no more than it misses."""
    totals = {}
    for package, classes in missed.items():
        total = Count()
        for name, lines in classes.items():
            found = count(lines)
            total += found - left_out.get((package, name), Count()).at_most(found)
        totals[package] = total
    return totals


def new_lines(lines: Iterable[Missed], known: Mapping[str, int]) -> Iterator[str]:
    """The missed lines packages.txt does not know, in words."""
    left = Counter(known)
    for line in lines:
        new: Counter[str] = Counter()
        for mark, times in marks_of(line):
            new[mark] = max(0, times - left[mark])
            left[mark] = max(0, left[mark] - times)
        if new[line.mark]:
            yield f"{line.number}"
        elif new[line.mark + "/"]:
            yield f"{line.number} (branches: {new[line.mark + '/']})"


def check(missed: Mapping[str, Mapping[str, list[Missed]]], packages: Mapping[str, Package],
          left_out: Mapping[tuple[str, str], Count]) -> tuple[list[str], list[str]]:
    """The faults, and what is to be told without failing: a number to lower, an allowance that was used."""
    faults = [f"{package} is in {PACKAGES}, and the report does not have it" for package in packages
              if package not in missed]
    notes = []
    for (package, name), limit in left_out.items():
        found = count(missed.get(package, {}).get(name, ()))
        if limit.over(found):
            notes.append(f"{EXCEPTIONS} leaves out {limit} of {package}/{name}, which misses {found}: lower it")
    for package, found in counts(missed, left_out).items():
        known = packages.get(package)
        if known is None:
            faults.append(f"{package} is in the report, and {PACKAGES} does not have it; it misses {found}")
        elif found.over(known.count + known.allowance):
            text = [f"{package} misses {found}, {PACKAGES} allows {known.count}"
                    f"{f', and {known.allowance} more' if known.reason else ''}; new:"]
            for name, lines in missed[package].items():
                new = list(new_lines(lines, known.marks.get(name, {})))
                if new:
                    text.append(f"  {name}: {', '.join(new)}")
            faults.append("\n".join(text))
        elif found.over(known.count):
            notes.append(f"{package} misses {found}, more than the {known.count} of {PACKAGES}: passed by its "
                         f"allowance of {known.allowance} ({known.reason})")
        elif known.count.over(found + known.allowance):
            notes.append(f"{package} misses {found}, fewer than the {known.count} of {PACKAGES}: lower them")
    return faults, notes


def write(missed: Mapping[str, Mapping[str, list[Missed]]], packages: Mapping[str, Package],
          left_out: Mapping[tuple[str, str], Count]) -> str:
    """The text of packages.txt for these missed lines, with the allowances it has."""
    parts = [HEADER]
    for package, found in sorted(counts(missed, left_out).items()):
        known = packages.get(package, Package())
        more = f" +{known.allowance.lines} +{known.allowance.branches} {known.reason}" if known.reason else ""
        parts.append(f"{package} {found.lines} {found.branches}{more}\n")
        for name, lines in sorted(missed[package].items()):
            words = [f"{mark}{times}" if mark.endswith("/") else mark
                     for line in lines for mark, times in marks_of(line)]
            parts.append(f"  {name} {' '.join(words)}\n")
    return "".join(parts)


def main(argv: Sequence[str] | None = None) -> int:
    """Runs the check, or writes the numbers."""
    parser = argparse.ArgumentParser(description="Checks that the tests cover no package less than before.")
    parser.add_argument("report", type=Path, help="the XML report of ./gradlew coverageReport")
    parser.add_argument("--checkout", type=Path, default=Path(__file__).resolve().parents[2],
                        help="the checkout the report is on (default: this one)")
    parser.add_argument("--write", action="store_true", help=f"put the report's numbers into {PACKAGES}")
    args = parser.parse_args(argv)
    try:
        missed = read_report(args.report, args.checkout)
        left_out = read_exceptions(args.checkout / EXCEPTIONS)
        packages = read_packages(args.checkout / PACKAGES)
        if args.write:
            (args.checkout / PACKAGES).write_text(write(missed, packages, left_out), encoding="utf-8")
            return 0
        faults, notes = check(missed, packages, left_out)
    except InputError as e:
        print(e, file=sys.stderr)
        return 2
    for fault in faults:
        print(fault)
    for note in notes:
        # a pull request shows it beside the checks, where the log of a passing job is not read
        print(f"::warning file={PACKAGES}::{note}" if os.environ.get("GITHUB_ACTIONS") else note)
    total = sum(counts(missed, left_out).values(), Count())
    print(f"{len(missed)} packages miss {total}, {len(faults)} faults")
    return 1 if faults else 0


if __name__ == "__main__":
    sys.exit(main())
