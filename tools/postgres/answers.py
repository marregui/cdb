"""Ask PostgreSQL 18.6 the statements of statements.py, and keep its answers for cdb's tests to compare with.

Usage:
  answers.py write                                  make the stored answers anew
  answers.py check                                  ask again, and compare with the stored answers
  answers.py random --seed N --count M --out FILE   ask M random statements of the seed N, and write FILE

It runs the image postgres:18.6 in a container of its own, without a port or a network, and removes it. The stored
file is engine/src/test/resources/postgres/answers.tsv, which PostgresAnswersTest reads; with CDB_POSTGRES_ANSWERS=FILE
that test reads FILE instead.

A line of the file holds fields between tabs. "setup" and a statement: run it first. Otherwise a group, a statement,
"ordered" or "any" (whether the statement orders its rows), the kinds of the columns, and a field for each row, its
values between "|". NULL is \\N; \\\\, \\n, \\t and \\p stand for a backslash, a line's end, a tab and "|". The
answer of a statement that fails is "error" in place of the kinds, and its SQLSTATE.

Exit codes: 0 done, and for check: the same answers; 1 for check: an answer differs; 2 PostgreSQL could not be asked.
"""

import argparse
import contextlib
import math
import os
import re
import subprocess
import sys
import time
from collections.abc import Callable, Iterator
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import statements  # noqa: E402

IMAGE = "postgres:18.6"
STORED = Path(__file__).resolve().parents[2] / "engine/src/test/resources/postgres/answers.tsv"
# an image that has to be pulled first takes most of it
START_SECONDS = 300.0
# all the statements take some 3 s
ASK_SECONDS = 300.0
POLL_SECONDS = 0.2
SHOWN = 20
NONE = "~null~"
MARK = "@@@"
VALUE_END, ROW_END = "\x1f", "\x1e\n"
KINDS = {"smallint": "whole", "integer": "whole", "bigint": "whole", "real": "floating", "double precision": "floating",
         "numeric": "number", "text": "text", "character varying": "text", "character": "text", "name": "text",
         "boolean": "boolean", "date": "timestamp", "timestamp without time zone": "timestamp",
         "timestamp with time zone": "timestamp"}
NUMBERS = ("whole", "floating", "number")
ESCAPES = (("\\", "\\\\"), ("\n", "\\n"), ("\t", "\\t"))
INSTANT = re.compile(r"(\d{4}-\d\d-\d\d)(?: (\d\d:\d\d:\d\d(?:\.\d+)?))?(?:\+00)?")
Statements = list[tuple[str, str]]


def escaped(text: str) -> str:
    """The text on one line and without a tab."""
    for mark, code in ESCAPES:
        text = text.replace(mark, code)
    return text


def is_ordered(statement: str) -> bool:
    """Whether the statement orders its own rows: an ORDER BY outside every bracket."""
    depth, outside = 0, []
    for mark in statement:
        depth += (mark == "(") - (mark == ")")
        if depth == 0:
            outside.append(mark)
    return "ORDER BY" in "".join(outside)


def script(setup: list[str], asked: Statements) -> str:
    """What psql is given: for each statement its columns, its rows, and the SQLSTATE of each of its parts."""
    lines = [text + "\n;" for text in setup] + [f"\\echo '{MARK}E' :ERROR"]
    for _, statement in asked:
        *before, last = statement.split("; ")
        lines.append(f"\\echo '{MARK}'")
        for part in before:
            lines += [part, ";", f"\\echo '{MARK}S' :SQLSTATE"]
        lines += [f"\\echo '{MARK}C'", last, "\\gdesc", f"\\echo '{MARK}R'", last, ";",
                  f"\\echo '{MARK}S' :SQLSTATE"]
    return "\n".join(lines) + "\n"


def kind_of(name: str) -> str:
    """The loose name of a type; the type's own name where cdb has none like it."""
    plain = name.split("(")[0]
    return KINDS.get(plain, plain)


def value_of(text: str, kind: str) -> str:
    """A value as the file holds it."""
    if text == NONE:
        return "\\N"
    if kind == "boolean":
        return "true" if text == "t" else "false"
    instant = INSTANT.fullmatch(text) if kind == "timestamp" else None
    if instant:
        return f"{instant[1]}T{instant[2] or '00:00:00'}"
    return escaped(text).replace("|", "\\p")


def table(text: str) -> list[list[str]]:
    """The rows of one of psql's answers."""
    body = text.removesuffix("\n")
    return [row.split(VALUE_END) for row in body.split(ROW_END)] if text else []


def answer(part: str, *, ordered: bool) -> list[str]:
    """One statement's answer, from what psql wrote about it: the fields after the statement."""
    way = "ordered" if ordered else "any"
    for state in re.findall(rf"^{MARK}S (\w+)$", part, re.MULTILINE):
        if state != "00000":
            return [way, "error", state]
    columns, rows = part.split(MARK + "C\n", 1)[1].split(MARK + "R\n", 1)
    kinds = [kind_of(name) for _, name in table(columns)]
    lines = ["|".join(value_of(value, kind) for value, kind in zip(row, kinds, strict=True))
             for row in table(rows[:rows.rindex(MARK + "S ")])]
    return [way, "|".join(kinds), *(lines if ordered else sorted(lines))]


def answers(output: str, setup: list[str], asked: Statements) -> list[str]:
    """The file's lines, from what psql wrote."""
    made, *parts = output.split(MARK + "\n")
    if made.strip() != MARK + "E false" or len(parts) != len(asked):
        raise RuntimeError(f"cannot read PostgreSQL's answers [setup={made.strip()}, statements={len(asked)}, "
                           f"answers={len(parts)}]")
    return ["setup\t" + escaped(text) for text in setup] + [
        "\t".join([group, escaped(statement), *answer(part, ordered=is_ordered(statement))])
        for (group, statement), part in zip(asked, parts, strict=True)]


def docker(*words: str, given: str | None = None) -> subprocess.CompletedProcess[str]:
    """One docker command, done or failed."""
    return subprocess.run(["docker", *words], input=given, capture_output=True, encoding="utf-8", timeout=ASK_SECONDS,
                          check=False)


@contextlib.contextmanager
def container() -> Iterator[str]:
    """A PostgreSQL of its own that compares texts byte by byte; removed at the end."""
    name = f"cdb-postgres-answers-{os.getpid()}"
    started = docker("run", "--detach", "--rm", "--network", "none", "--name", name, "--env",
                     "POSTGRES_HOST_AUTH_METHOD=trust", "--env", "POSTGRES_INITDB_ARGS=--locale=C --encoding=UTF8",
                     IMAGE)
    try:
        if started.returncode:
            raise RuntimeError(f"cannot start PostgreSQL [image={IMAGE}]: {started.stderr.strip()}")
        end = time.monotonic() + START_SECONDS
        # the server that makes the database first does not listen on an address, so this waits for the second one
        while docker("exec", name, "pg_isready", "--host", "127.0.0.1").returncode:
            if time.monotonic() > end:
                raise RuntimeError(f"PostgreSQL did not start [seconds={START_SECONDS:.0f}]")
            time.sleep(POLL_SECONDS)
        yield name
    finally:
        docker("rm", "--force", "--volumes", name)


def postgres(text: str) -> str:
    """What psql writes for a script, on a new database; it goes on after an error."""
    with container() as name:
        done = docker("exec", "--interactive", name, "psql", "--username", "postgres", "--no-psqlrc", "--quiet",
                      "--no-align", "--tuples-only", "--field-separator", VALUE_END, "--record-separator", ROW_END,
                      "--pset", f"null={NONE}", given=text)
    if done.returncode:
        raise RuntimeError(f"psql failed [exit={done.returncode}]: {done.stderr.strip()[-500:]}")
    return done.stdout


def ask(setup: list[str], asked: Statements, psql: Callable[[str], str] = postgres) -> list[str]:
    """PostgreSQL's answers as the file's lines, each with cdb's form of the statement."""
    theirs = [(group, statements.named(text, statements.POSTGRES)) for group, text in asked]
    made = [statements.named(text, statements.POSTGRES) for text in setup]
    lines = answers(psql(script(made, theirs)), setup, theirs)
    texts = setup + [text for _, text in asked]
    out = []
    for line, text in zip(lines, texts, strict=True):
        group, _, *rest = line.split("\t")
        out.append("\t".join([group, escaped(statements.named(text, statements.CDB)), *rest]))
    return out


def same(one: str, other: str) -> bool:
    """Whether two lines hold one answer: numbers to 12 digits, as the last ones depend on the machine."""
    left, right = one.split("\t"), other.split("\t")
    if left[:4] != right[:4] or len(left) != len(right) or len(left) < 5 or left[3] == "error":
        return left == right
    kinds = left[3].split("|")
    for row, twin in zip(left[4:], right[4:], strict=True):
        for kind, value, double in zip(kinds, row.split("|"), twin.split("|"), strict=True):
            near = (kind in NUMBERS and "\\N" not in (value, double)
                    and math.isclose(float(value), float(double), rel_tol=1e-12, abs_tol=1e-12))
            if value != double and not near:
                return False
    return True


def differences(stored: list[str], fresh: list[str]) -> list[str]:
    """What the fresh answers change, as lines to read."""
    old = {tuple(line.split("\t")[:2]): line for line in stored}
    new = {tuple(line.split("\t")[:2]): line for line in fresh}
    out = [f"no longer asked: {line}" for key, line in old.items() if key not in new]
    for key, line in new.items():
        if key not in old:
            out.append(f"not stored: {line}")
        elif not same(old[key], line):
            out.append(f"stored: {old[key]}\n   now: {line}")
    return out


def write(path: Path, lines: list[str]) -> None:
    """Replace the file by these lines, whole or not at all."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fresh = path.with_name(path.name + ".new")
    fresh.write_text("".join(line + "\n" for line in lines), encoding="utf-8")
    os.replace(fresh, path)


def main(argv: list[str]) -> int:
    """Runs one of the three commands."""
    parser = argparse.ArgumentParser(description="Ask PostgreSQL 18.6 the statements cdb is compared on.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("write", help="make the stored answers anew")
    commands.add_parser("check", help="ask again, and compare with the stored answers")
    generated = commands.add_parser("random", help="ask random statements, and write their answers to a file")
    generated.add_argument("--seed", type=int, required=True)
    generated.add_argument("--count", type=int, required=True)
    generated.add_argument("--out", type=Path, required=True)
    options = parser.parse_args(argv)
    try:
        if options.command == "random":
            print(f"seed {options.seed}")
            generator = statements.Generator(options.seed)
            lines = ask(generator.setup(), generator.statements(options.count))
        else:
            lines = ask(statements.setup(), statements.corpus())
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as e:
        print(e, file=sys.stderr)
        return 2
    if options.command == "check":
        changed = differences(STORED.read_text(encoding="utf-8").splitlines(), lines)
        print("\n".join(changed[:SHOWN]))
        print(f"{len(lines)} lines, {len(changed)} differ from {STORED.name}")
        return 1 if changed else 0
    path = options.out if options.command == "random" else STORED
    write(path, lines)
    print(f"{len(lines)} lines in {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
