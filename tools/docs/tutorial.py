"""Runs the README's quick start and then the SQL tutorial as a reader does, in the pages' order on one new cdb, and
compares what each example answers with what the page prints.

Usage: python3 -I tools/docs/tutorial.py <jar> [--checkout <folder>]. Needs Java 25, bash and curl; without psql the
quick start's psql command is left out of the run and of its count, and the run says so; where CI is set it is a fault.

What runs: the shell blocks of the README's "Quick start" with the jar given in place of the download and free ports in
place of the page's; the SQL of its "See it work"; the SQL of docs/cdb-sql.md up to section 13.4; then, with cdb stopped
and started again as that section says, its shell and SQL blocks on files. A CREATE TABLE the page repeats word for
word, to explain it, runs once. A printed result belongs to the example before it, whatever the page says between the
two; one without an example is a fault. Where the page prints an error, the statement has to be refused with it.

Exit codes: 0 every example answers as printed, 1 at least one does not, 2 the arguments are wrong or cdb cannot start.
"""

import argparse
import contextlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterable, Iterator, Sequence
from dataclasses import dataclass, replace
from pathlib import Path

README = "README.md"
SQL_PAGE = "docs/cdb-sql.md"
FILES = "\n### 13.4 "
FILES_END = "\n## 14. "
# how the page says to make the files folder, and the option to start cdb with
RESTART = re.compile(r"stop cdb, make the folder with `([^`]+)`, and start cdb with the command you used before and "
                     r"`([^`]+)` at its end")
# the ports the README names, for HTTP and for the PostgreSQL wire
HTTP_PORT = "9100"
PG_PORT = "8813"
SECRET = "cdb-data/auth/secret"
# the languages of the blocks that run; any other block is a printed result
RUN = frozenset({"sql", "sh"})
# a code block and its language
BLOCK = re.compile(r"^```([^\n`]*)\n(.*?)^```\n", re.MULTILINE | re.DOTALL)
SERVING = re.compile(r"^cdb serving \[.*\bport=(\d+), pgPort=(\d+)", re.MULTILINE)
INSTANT = re.compile(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d+))?Z")
STATEMENT_END = re.compile(r";\s*\n")
JAR = re.compile(r"-cp (\S+\.jar) ")
COLUMN_GAP = re.compile(r" {2,}")
START_SECONDS = 60.0
STOP_SECONDS = 80.0
STATEMENT_SECONDS = 60
SHOWN_FAULTS = 12


@dataclass(frozen=True, slots=True)
class Example:
    """A code block of a page, with the answer the page prints for it, if any. An answer without an example is one
    itself, in the language of answers."""

    page: str
    line: int
    language: str
    code: str
    answer: str | None


@dataclass(frozen=True, slots=True)
class Answer:
    """What a statement answered: its column names and its rows, or the text of its refusal."""

    columns: tuple[str, ...] = ()
    rows: tuple[tuple[str, ...], ...] = ()
    refusal: str | None = None


def examples(page: str, text: str, start: str, end: str) -> list[Example]:
    """The blocks of a page from the text `start` to the next `end`, each answer with the SQL or shell block before it.

    Raises ValueError when `start` or `end` is missing.
    """
    first = text.find(start)
    last = text.find(end, first + len(start))
    if first < 0 or last < 0:
        raise ValueError(f"{page} has no part from {start.strip()!r} to {end.strip()!r}")
    found: list[Example] = []
    for block in BLOCK.finditer(text, first, last):
        if block[1] not in RUN and found and found[-1].language in RUN and found[-1].answer is None:
            found[-1] = replace(found[-1], answer=block[2])
        else:
            found.append(Example(page, text.count("\n", 0, block.start()) + 1, block[1], block[2], None))
    return found


def unclaimed(blocks: Iterable[Example]) -> Iterator[str]:
    """A line for each printed result that no example stands before."""
    for block in blocks:
        if block.language not in RUN:
            yield f"{block.page}:{block.line}: no example claims this result: {block.code.partition('\n')[0]}"


def statements(block: str) -> list[str]:
    """The statements of an SQL block, each without its semicolon."""
    return [part.strip().removesuffix(";") for part in STATEMENT_END.split(block) if part.strip()]


def same_instant(value: str) -> str:
    """The value with the zeros cut that end the fraction of an instant: pages print fewer digits than cdb."""
    found = INSTANT.fullmatch(value)
    if not found:
        return value
    fraction = (found[2] or "").rstrip("0")
    return f"{found[1]}.{fraction}Z" if fraction else f"{found[1]}Z"


def cell(value: object) -> str:
    """A JSON value of an answer as the pages print it."""
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return str(value).lower()
    if isinstance(value, list):
        return "[" + ",".join("null" if element is None else str(element) for element in value) + "]"
    return same_instant(str(value))


def printed(text: str, plan: bool) -> Answer:
    """The answer a page prints: a line of column names, then the rows; a plan is its lines alone."""
    lines = [line.rstrip() for line in text.splitlines()]
    if plan:
        return Answer(rows=tuple((line,) for line in lines))
    header, *rows = [COLUMN_GAP.split(line) for line in lines]
    return Answer(tuple(header), tuple(tuple(same_instant(value) for value in row) for row in rows))


def compare(example: Example, answer: Answer) -> str | None:
    """What differs between the last answer of an SQL example and the page, or None."""
    if example.answer is None:
        return None
    plan = statements(example.code)[-1].upper().startswith("EXPLAIN")
    expected = printed(example.answer, plan)
    got = answer
    if plan:
        # a page may print a plan's first lines only, as the lines on a view are followed by the plan of its query
        got = Answer(rows=tuple((row[0].rstrip(),) for row in answer.rows[:len(expected.rows)]))
    if expected.columns != got.columns:
        return f"the page prints the columns {expected.columns}, cdb answers {got.columns}"
    if expected.rows != got.rows:
        return "the page prints\n" + lines_of(expected) + "\n  cdb answers\n" + lines_of(got)
    return None


def lines_of(answer: Answer) -> str:
    """The rows of an answer, one indented line each."""
    return "\n".join("    " + "  ".join(row) for row in answer.rows) or "    no rows"


def run_sql(blocks: Sequence[Example], execute: Callable[[str], Answer]) -> Iterator[str]:
    """Runs the SQL blocks in order and yields a line or more for each that fails or answers otherwise."""
    created = set()
    for example in blocks:
        if example.language not in RUN:
            continue
        answer = Answer()
        for statement in statements(example.code):
            words = " ".join(statement.split()).replace("( ", "(").replace(" )", ")")
            if words in created:
                continue
            if words.startswith("CREATE TABLE "):
                created.add(words)
            answer = execute(statement)
            if answer.refusal is not None:
                if example.answer is not None and answer.refusal == example.answer.strip():
                    break
                yield f"{example.page}:{example.line}: {words[:90]}\n  is refused: {answer.refusal}"
                break
        else:
            difference = compare(example, answer)
            if difference:
                yield f"{example.page}:{example.line}: {difference}"


@dataclass(frozen=True, slots=True)
class Cdb:
    """A cdb started by the README's own command in an empty folder."""

    folder: Path
    port: str
    pg_port: str

    def execute(self, statement: str) -> Answer:
        """The answer of one statement over HTTP, as the owner."""
        secret = (self.folder / SECRET).read_text(encoding="utf-8").strip()
        query = urllib.parse.urlencode({"query": statement})
        request = urllib.request.Request(f"http://127.0.0.1:{self.port}/exec?{query}",
                                         headers={"Authorization": f"Bearer {secret}"})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(request, timeout=STATEMENT_SECONDS) as response:
                # the digits of a number are compared as cdb wrote them
                reply = json.load(response, parse_float=str)
        except urllib.error.HTTPError as error:
            with error:
                return Answer(refusal=json.load(error)["error"])
        return Answer(tuple(column["name"] for column in reply.get("columns", [])),
                      tuple(tuple(cell(value) for value in row) for row in reply.get("dataset", [])))

    def shell(self, commands: str) -> subprocess.CompletedProcess[str]:
        """Runs a shell block of the page in the folder, with the server's ports in place of the page's."""
        commands = commands.replace(HTTP_PORT, self.port).replace(PG_PORT, self.pg_port)
        return subprocess.run(["bash", "-euo", "pipefail", "-c", commands], cwd=self.folder, check=False,
                              capture_output=True, text=True, encoding="utf-8", timeout=STATEMENT_SECONDS,
                              env={**os.environ, "NO_PROXY": "*"})


def start_command(block: str) -> tuple[str, str]:
    """The command of the quick start's first block that starts cdb, and the name of the jar it runs.

    Raises ValueError when the block holds anything but the download, its check and the start.
    """
    commands = [line.strip() for line in block.replace("\\\n", " ").splitlines() if line.strip()]
    *download, start = commands
    jar = JAR.search(start)
    if not start.startswith("java ") or not jar or any(not line.startswith(("curl ", "shasum ")) for line in download):
        raise ValueError(f"{README}: the quick start does not begin with a download and a java command")
    return start, jar[1]


@contextlib.contextmanager
def serving(block: str, jar: Path, folder: Path, option: str = "") -> Iterator[Cdb]:
    """Starts cdb in the folder as the quick start's first block says, `option` at the end, and stops it in the end."""
    command, name = start_command(block)
    if not (folder / name).is_symlink():
        (folder / name).symlink_to(jar)
    command = command.replace(f" {HTTP_PORT} ", " 0 ").replace(f"--pg-port {PG_PORT}", "--pg-port 0")
    log = folder / "cdb.log"
    with log.open("wb") as output:
        process = subprocess.Popen(["bash", "-c", f"exec {command} {option}"], cwd=folder, stdout=output, stderr=output,
                                   start_new_session=True)
    try:
        deadline = time.monotonic() + START_SECONDS
        while True:
            said = log.read_text(encoding="utf-8", errors="replace")
            ports = SERVING.search(said)
            if ports:
                break
            if process.poll() is not None or time.monotonic() > deadline:
                raise OSError(f"cdb did not start:\n{said}")
            time.sleep(0.05)
        try:
            yield Cdb(folder, ports[1], ports[2])
        except OSError as error:
            raise OSError(f"{error}\ncdb said:\n{log.read_text(encoding='utf-8', errors='replace')}") from error
    finally:
        # macOS answers EPERM for a group whose processes have all ended
        with contextlib.suppress(ProcessLookupError, PermissionError):
            os.killpg(process.pid, signal.SIGTERM)
        try:
            process.wait(STOP_SECONDS)
        except subprocess.TimeoutExpired:
            # the group may end between the wait and the kill
            with contextlib.suppress(ProcessLookupError, PermissionError):
                os.killpg(process.pid, signal.SIGKILL)
            process.wait()


def needs_psql(example: Example) -> bool:
    """Whether a shell block runs psql, which not every machine has."""
    return example.language == "sh" and "psql " in example.code


def run_shell(blocks: Iterable[Example], cdb: Cdb, has_psql: bool) -> Iterator[str]:
    """Runs shell blocks in order, and yields a line or more for each that fails or prints otherwise."""
    for example in blocks:
        if example.language not in RUN:
            continue
        if needs_psql(example) and not has_psql:
            if os.environ.get("CI"):
                yield f"{example.page}:{example.line}: not run, there is no psql here"
            else:
                print(f"{example.page}:{example.line}: not run, there is no psql here", file=sys.stderr)
            continue
        ran = cdb.shell('SECRET="$(cat ' + SECRET + ')"\n' + example.code)
        if ran.returncode:
            yield f"{example.page}:{example.line}: exit {ran.returncode}: {ran.stderr.strip()}"
        elif example.answer is not None:
            # the page breaks the one line of the answer, and says so
            expected = example.answer.replace("\n", "")
            got = ran.stdout.strip()
            if got != expected:
                yield f"{example.page}:{example.line}: the page prints\n    {expected}\n  cdb answers\n    {got}"


def restart_steps(sql_page: str) -> tuple[str, str]:
    """The command section 13.4 gives to make the files folder, and the option it adds to the one that starts cdb.

    Raises ValueError when the page does not say them.
    """
    found = RESTART.search(" ".join(sql_page.split()))
    if not found:
        raise ValueError(f"{SQL_PAGE} does not say how to start cdb with a files folder")
    return found[1], found[2]


def run_files(blocks: Iterable[Example], cdb: Cdb) -> Iterator[str]:
    """Runs the shell and SQL blocks on files in order, and yields a line or more for each that fails."""
    for example in blocks:
        if example.language == "sh":
            yield from run_shell([example], cdb, has_psql=False)
        else:
            yield from run_sql([example], cdb.execute)


def check(checkout: Path, jar: Path, folder: Path, faults: list[str]) -> int:
    """The number of examples that ran. What is wrong with them goes into `faults` as it is found, so that it is there
    when cdb ends in the middle."""
    readme = (checkout / README).read_text(encoding="utf-8")
    sql_page = (checkout / SQL_PAGE).read_text(encoding="utf-8")
    first, *shell = examples(README, readme, "\n## Quick start\n", "\n### ")
    live = examples(README, readme, "\n## See it work\n", "\n## ")
    tutorial = examples(SQL_PAGE, sql_page, "# ", FILES)
    files = examples(SQL_PAGE, sql_page, FILES, FILES_END)
    make_folder, option = restart_steps(sql_page)
    blocks = [first, *shell, *live, *tutorial, *files]
    has_psql = shutil.which("psql") is not None
    faults.extend(unclaimed(blocks))
    if first.answer is not None:
        faults.append(f"{README}:{first.line}: the result printed for the start is not compared")
    with serving(first.code, jar, folder) as cdb:
        faults.extend(run_shell(shell, cdb, has_psql))
        faults.extend(run_sql(live, cdb.execute))
        faults.extend(run_sql(tutorial, cdb.execute))
    made = cdb.shell(make_folder)
    if made.returncode:
        faults.append(f"{SQL_PAGE}: {make_folder}: exit {made.returncode}: {made.stderr.strip()}")
    else:
        with serving(first.code, jar, folder, option) as cdb:
            faults.extend(run_files(files, cdb))
    return sum(block.language in RUN and (has_psql or not needs_psql(block)) for block in blocks)


def show(faults: Sequence[str]) -> None:
    """Prints the first faults, and how many more there are."""
    for fault in faults[:SHOWN_FAULTS]:
        print(fault)
    if len(faults) > SHOWN_FAULTS:
        print(f"and {len(faults) - SHOWN_FAULTS} more, which may follow from these")


def main(argv: Sequence[str] | None = None) -> int:
    """Run the pages against the jar and print what is wrong."""
    parser = argparse.ArgumentParser(description="Runs the quick start and the SQL tutorial on one new cdb.")
    parser.add_argument("jar", type=Path, help="the runnable jar, as ./gradlew shadowJar builds it")
    parser.add_argument("--checkout", type=Path, default=Path(__file__).resolve().parents[2],
                        help="the checkout whose pages run; the one that holds this file unless given")
    arguments = parser.parse_args(argv)
    if not arguments.jar.is_file():
        print(f"there is no jar {arguments.jar}", file=sys.stderr)
        return 2
    faults: list[str] = []
    try:
        with tempfile.TemporaryDirectory(prefix="cdb-tutorial-") as folder:
            count = check(arguments.checkout, arguments.jar.resolve(), Path(folder), faults)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        show(faults)
        print(error, file=sys.stderr)
        return 2
    show(faults)
    print(f"{count} examples, {len(faults)} do not run as written", file=sys.stderr)
    return 1 if faults else 0


if __name__ == "__main__":
    # cdb has a session of its own, so only this process stops it: SIGTERM unwinds as Ctrl-C does
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(128 + signal.SIGTERM))
    sys.exit(main())
