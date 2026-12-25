"""cdb, QuestDB and DuckDB on one gateway's data: load, 16 questions, small writes, start, memory and disk.

Usage: bench.py --cdb JAR --questdb DIR [--rows N] [--rounds N] [--work DIR] [--out FILE] (see --help).
tools/bench/bench.sh fetches the versions the page names and runs this. Needs the DuckDB package:
pip install duckdb==2.0.1.

Each round takes the engines in another order, on empty data; six rounds take all six orders. The stream and the small
writes have rounds of their own, `--write-rounds`; four give every engine every place once. A question is asked
unmeasured for `--warm-up` seconds and then `--repeats` times; its answers must agree across the engines, else the run
ends with exit code 1 and no table. Writes its data, servers' folders and logs under --work, the raw measurements as
JSON to --out, and the tables in Markdown to stdout.

Exit codes: 0 done, 1 an engine failed or two answers differ, 2 a usage error or no DuckDB package.
"""

import argparse
import http.client
import importlib.util
import itertools
import json
import math
import os
import platform
import signal
import statistics
import subprocess
import sys
import time
from collections import defaultdict
from collections.abc import Iterator, Mapping, Sequence
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
from dataclasses import dataclass
from pathlib import Path

import workload
from engines import MEGABYTE, Cdb, DuckDb, Engine, EngineError, QuestDb, Sampler, Setup, resident_mb

LIVE = "ts TIMESTAMP, sensor {symbol}, gateway {symbol}, temperature DOUBLE, vibration DOUBLE, status {long}"
STREAM_ROWS = 1_000_000
STREAM_BATCH = 1_000
STREAM_CLIENTS = 4
WRITE_SECONDS = 5.0
WRITE_CLIENTS = (1, 8)
WARM_WRITES = 200
RESTARTS = 3
# the first three put every engine in every place once, the six hold every order
ORDERS = ((0, 1, 2), (1, 2, 0), (2, 0, 1), (0, 2, 1), (2, 1, 0), (1, 0, 2))
# four rows give each of the four engines every place once, and after every other one once
WRITE_ORDERS = ((0, 1, 3, 2), (1, 2, 0, 3), (2, 3, 1, 0), (3, 0, 2, 1))
FEWEST_ROWS = 1_000

Results = dict[str, dict[str, list[float]]]


class AnswersDiffer(Exception):
    """Two engines answered one question differently."""


def same(left: object, right: object, tolerance: float) -> bool:
    """Whether two answers agree: numbers within a relative `tolerance`, times as instants, the rest exactly."""
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(same(a, b, tolerance) for a, b in zip(left, right, strict=True))
    if isinstance(left, int | float) and isinstance(right, int | float):
        return math.isclose(left, right, rel_tol=tolerance)
    return left == right


def check(query: workload.Query, answers: Mapping[str, list[list[object]]]) -> None:
    """Raise AnswersDiffer when an engine's answer is not the first one's, or when there are no rows to compare."""
    (first, expected), *others = answers.items()
    if not expected:
        raise AnswersDiffer(f"{query.name}: {first} answers no rows")
    for name, answer in others:
        if not same(expected, answer, query.tolerance):
            pairs = zip(expected, answer, strict=False)
            shown = next(((a, b) for a, b in pairs if not same(a, b, query.tolerance)), "")
            raise AnswersDiffer(f"{query.name}: {first} has {len(expected)} rows, {name} {len(answer)}; first {shown}")


@contextmanager
def started(engine: Engine) -> Iterator[None]:
    """The engine started; stopped at the end whatever happens. An error at the stop never hides an earlier one."""
    try:
        engine.start()
        yield
    except BaseException:
        try:
            engine.stop()
        except EngineError as error:
            print(f"bench: and then: {error}", file=sys.stderr)
        raise
    engine.stop()


@contextmanager
def running(engine: Engine) -> Iterator[Sampler]:
    """The engine started as by `started`, and its memory sampled."""
    with started(engine):
        sampler = Sampler(engine.pid)
        try:
            yield sampler
        finally:
            sampler.stop()


def sql_of(engine: Engine, query: workload.Query) -> str:
    """The question in the engine's dialect."""
    if isinstance(engine, DuckDb):
        return query.duckdb
    return query.cdb if isinstance(engine, Cdb) else query.questdb


def load(engine: Engine, rows: int, record: "Recorder") -> None:
    """Create and load the three tables, recording the seconds each took."""
    columns = {"readings": workload.READINGS, "calibrations": workload.CALIBRATIONS, "events": workload.EVENTS}
    for table in workload.TABLES:
        engine.create(table, columns[table])
        record.add(f"load {table} s", engine.name, engine.load(table, rows))


def ask_all(engine: Engine, warm_up: float, repeats: int, record: "Recorder") -> dict[str, list[list[object]]]:
    """Ask every question for `warm_up` seconds unmeasured, then `repeats` times measured; return the answers."""
    answers = {}
    for query in workload.QUERIES:
        sql = sql_of(engine, query)
        warm = time.monotonic() + warm_up
        answers[query.name] = engine.ask(sql)
        while time.monotonic() < warm:
            engine.ask(sql)
        times = []
        for _ in range(repeats):
            answer, took = engine.timed(sql)
            times.append(took)
            if not same(answers[query.name], answer, query.tolerance):
                raise AnswersDiffer(f"{query.name}: {engine.name} answers itself differently")
        record.add(f"query {query.name} ms", engine.name, statistics.median(times))
    return answers


class Recorder:
    """The measurements: for each measure and engine, one number a round."""

    def __init__(self) -> None:
        self.results: Results = defaultdict(lambda: defaultdict(list))

    def add(self, measure: str, engine: str, value: float) -> None:
        """Keep one number."""
        self.results[measure][engine].append(round(value, 4))


def post_lines(connection: http.client.HTTPConnection, body: bytes) -> None:
    """Send line protocol and wait for the server to accept it; raise EngineError when it does not."""
    connection.request("POST", "/write", body, {"Content-Type": "text/plain"})
    response = connection.getresponse()
    text = response.read()
    if response.status != 204:
        raise EngineError(f"/write answered {response.status}: {text[:300]!r}")


def stream(engine: Engine, record: Recorder) -> None:
    """Send `STREAM_ROWS` rows in batches from `STREAM_CLIENTS` connections, until all are readable.

    The whole stream is sent once unmeasured, into a table then dropped: a server's first rows run uncompiled Java.
    """
    step = workload.DAY_MICROS // STREAM_ROWS
    batches = [
        "\n".join(workload.line(n, workload.START_MICROS + n * step) for n in range(at, at + STREAM_BATCH)).encode()
        for at in range(0, STREAM_ROWS, STREAM_BATCH)
    ]

    def send(mine: Sequence[bytes]) -> None:
        connection = http.client.HTTPConnection("127.0.0.1", engine.setup.port, timeout=60)
        try:
            for body in mine:
                post_lines(connection, body)
        finally:
            connection.close()

    for measured in (False, True):
        engine.create("live", LIVE)
        began = time.perf_counter()
        with ThreadPoolExecutor(STREAM_CLIENTS) as pool:
            list(pool.map(send, [batches[client::STREAM_CLIENTS] for client in range(STREAM_CLIENTS)]))
        engine.settle("live", STREAM_ROWS)
        if measured:
            record.add("stream rows/s", engine.name, STREAM_ROWS / (time.perf_counter() - began))
        engine.ask("DROP TABLE live")


@dataclass(frozen=True, slots=True)
class Written:
    """What one client of the small writes did: milliseconds of each measured write, rows in all, processor seconds."""

    times: list[float]
    rows: int
    processor: float


def client_writes(port: int, clients: int) -> list[Written]:
    """Run `clients` processes of writes.py, released together; return their reports, or raise EngineError."""
    script = str(Path(__file__).with_name("writes.py"))
    commands = [
        [sys.executable, script, str(port), str(client), str(clients), str(WRITE_SECONDS), str(WARM_WRITES)]
        for client in range(clients)
    ]
    pipe = subprocess.PIPE
    running_clients = [subprocess.Popen(c, stdin=pipe, stdout=pipe, text=True, encoding="utf-8") for c in commands]
    try:
        # one that failed prints nothing, and its exit code is read below
        for client in running_clients:
            client.stdout.readline()
        for client in running_clients:
            with suppress(BrokenPipeError):
                client.stdin.write("go\n")
                client.stdin.flush()
        reports = [client.communicate(timeout=WRITE_SECONDS + 60)[0] for client in running_clients]
    except subprocess.TimeoutExpired as error:
        raise EngineError(f"a client of the small writes did not end: {error}") from None
    finally:
        for client in running_clients:
            client.kill()
            client.wait()
    if any(client.returncode for client in running_clients):
        raise EngineError("a client of the small writes failed; its error is above")
    return [Written(**json.loads(report)) for report in reports]


def small_writes(engine: Engine, clients: int, record: Recorder) -> None:
    """Send one row a request from `clients` connections for `WRITE_SECONDS`; record rows a second and latencies.

    DuckDB has no server, so its one client is its own process, and its rate is that of its statements back to back.
    """
    engine.create("live", LIVE)
    if engine.serves:
        reports = client_writes(engine.setup.port, clients)
        times = list(itertools.chain.from_iterable(report.times for report in reports))
        rows, rate = sum(report.rows for report in reports), len(times) / WRITE_SECONDS
        # the clients share the machine with the server, so what they take, the server does not have
        busy = 100 * sum(report.processor for report in reports) / (WRITE_SECONDS * (os.cpu_count() or 1))
        record.add(f"processors the write clients take %, {clients} at once", engine.name, busy)
    else:
        for number in range(WARM_WRITES):
            engine.ask(insert_of(number))
        times, rows, end = [], WARM_WRITES, time.monotonic() + WRITE_SECONDS
        while time.monotonic() < end:
            times.append(engine.timed(insert_of(rows))[1])
            rows += 1
        rate = 1000 * len(times) / sum(times)
    engine.settle("live", rows)
    times.sort()
    record.add(f"writes/s, {clients} at once", engine.name, rate)
    record.add(f"write median ms, {clients} at once", engine.name, statistics.median(times))
    record.add(f"write p99 ms, {clients} at once", engine.name, times[len(times) * 99 // 100])
    engine.ask("DROP TABLE live")


def insert_of(number: int) -> str:
    """The INSERT of one row for DuckDB."""
    return (
        f"INSERT INTO live VALUES (make_timestamp({workload.START_MICROS + number * 1000}), "
        f"'s{number % workload.SENSORS:04d}', 'g{number % workload.GATEWAYS:02d}', {number % 1024 / 1024}, "
        f"{number % 512 / 1024}, {number % 4})"
    )


def analytic_round(engine: Engine, options: argparse.Namespace, record: Recorder) -> dict[str, list[list[object]]]:
    """One engine's part of a round: load, questions, disk, memory, restarts."""
    engine.wipe()
    with running(engine) as sampler:
        load(engine, options.rows, record)
        record.add("memory while loading MB", engine.name, sampler.peak_mb)
    with running(engine) as sampler:
        answers = ask_all(engine, options.warm_up, options.repeats, record)
        record.add("memory while asking MB", engine.name, sampler.peak_mb)
        if sys.platform == "linux":
            record.add("memory while asking, without mapped files MB", engine.name, sampler.peak_unmapped_mb)
        record.add("disk MB", engine.name, engine.disk_mb())
    for _ in range(RESTARTS):
        began = time.perf_counter()
        with started(engine):
            engine.settle("readings", workload.rows_of("readings", options.rows))
            record.add("start to first answer s", engine.name, time.perf_counter() - began)
            record.add("memory after start MB", engine.name, resident_mb(engine.pid)[0])
    engine.wipe()
    return answers


def load_round(engine: Engine, rows: int, record: Recorder) -> None:
    """The load alone, on empty data."""
    engine.wipe()
    with running(engine):
        load(engine, rows, record)
    engine.wipe()


def durable_round(engine: Engine, record: Recorder) -> None:
    """One engine's stream and small writes, on empty data."""
    engine.wipe()
    with running(engine):
        if engine.serves:
            stream(engine, record)
        for clients in WRITE_CLIENTS:
            if engine.serves or clients == 1:
                small_writes(engine, clients, record)
    engine.wipe()


def in_turn(engines: Sequence[Engine], orders: Sequence[Sequence[int]], turn: int) -> list[Engine]:
    """The engines in the order of round `turn`, counted from 0; the orders repeat when there are more rounds."""
    return [engines[place] for place in orders[turn % len(orders)]]


def host() -> dict[str, object]:
    """The machine the numbers belong to."""
    model = platform.processor() or platform.machine()
    if sys.platform == "darwin":
        sysctl = ["sysctl", "-n", "machdep.cpu.brand_string"]
        model = subprocess.run(sysctl, capture_output=True, text=True, encoding="utf-8", check=True, timeout=10).stdout
    elif Path("/proc/cpuinfo").exists():
        with Path("/proc/cpuinfo").open(encoding="utf-8") as cpus:
            model = next((row.split(":", 1)[1] for row in cpus if row.startswith("model name")), model)
    memory = os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") // MEGABYTE
    return {"cpu": model.strip(), "cpus": os.cpu_count(), "memory_mb": memory, "os": platform.platform()}


def tables(results: Mapping[str, Mapping[str, Sequence[float]]]) -> str:
    """The results as one Markdown table: the median of the rounds, and their smallest and largest."""
    names = list(dict.fromkeys(itertools.chain.from_iterable(results.values())))
    rows = [f"| Measure | {' | '.join(names)} |", f"|---|{'---|' * len(names)}"]
    for measure, by_engine in results.items():
        cells = []
        for name in names:
            values = by_engine.get(name)
            spread = f" ({number(min(values))}–{number(max(values))})" if values else ""
            cells.append(f"{number(statistics.median(values))}{spread}" if values else "")
        rows.append(f"| {measure} | {' | '.join(cells)} |")
    return "\n".join(rows)


def number(value: float) -> str:
    """Three significant digits, whole from 100 up."""
    return f"{value:,.0f}" if value >= 100 else f"{value:.3g}"


def _arguments(argv: Sequence[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Compare cdb, QuestDB and DuckDB on one gateway's data.")
    parser.add_argument("--cdb", type=Path, required=True, help="cdb's jar with its dependencies")
    parser.add_argument("--questdb", type=Path, required=True, help="QuestDB's unpacked distribution")
    parser.add_argument("--java", default="java", help="Java 25 for cdb, and for a QuestDB without its own")
    parser.add_argument("--rows", type=int, default=10_000_000, help="readings (default: 10,000,000)")
    parser.add_argument("--rounds", type=int, default=6, help="rounds, each on empty data (default: 6)")
    parser.add_argument("--repeats", type=int, default=5, help="measured asks of a question in a round (default: 5)")
    parser.add_argument("--warm-up", type=float, default=2.0, help="seconds a question is asked first (default: 2)")
    parser.add_argument("--memory-mb", type=int, default=4096, help="memory given to each engine (default: 4096)")
    parser.add_argument("--port", type=int, default=19400, help="first of three free ports (default: 19400)")
    parser.add_argument("--write-rounds", type=int, default=4, help="rounds of stream and small writes (default: 4)")
    parser.add_argument("--work", type=Path, default=Path("bench-work"), help="folder for data and logs")
    parser.add_argument("--out", type=Path, default=Path("bench.json"), help="file for the raw measurements")
    options = parser.parse_args(argv)
    if options.rows < FEWEST_ROWS:
        parser.error(f"--rows must be {FEWEST_ROWS} or more")
    return options


def main(argv: Sequence[str] | None = None) -> int:
    """Run the benchmark; see the module's text for the exit codes."""
    options = _arguments(argv)
    if importlib.util.find_spec("duckdb") is None:
        print("the DuckDB package is missing: pip install duckdb==2.0.1", file=sys.stderr)
        return 2
    # a stop from outside ends the servers too
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    files = (options.work / f"files-{options.rows}").resolve()
    workload.generate(files, options.rows)
    homes = (options.work / "engines").resolve()
    homes.mkdir(parents=True, exist_ok=True)
    options.out.parent.mkdir(parents=True, exist_ok=True)
    setup = Setup(homes, files, options.memory_mb, os.cpu_count() or 1, options.port)
    cdb = Cdb("cdb", setup, options.java, options.cdb.resolve())
    questdb = QuestDb("QuestDB", setup, options.java, options.questdb.resolve())
    synced = QuestDb("QuestDB, sync", setup, options.java, options.questdb.resolve(), sync=True)
    duckdb = DuckDb("DuckDB", setup)
    analytic, durable = [cdb, questdb, duckdb], [cdb, synced, questdb, duckdb]
    record = Recorder()
    try:
        for turn in range(options.rounds):
            order = in_turn(analytic, ORDERS, turn)
            names = ", ".join(engine.name for engine in order)
            print(f"round {turn + 1} of {options.rounds}: {names}", file=sys.stderr, flush=True)
            answers = {}
            # the synced QuestDB answers as the other one does, so it only loads, in another place each round
            for place, engine in enumerate([*order, None]):
                if options.write_rounds and place == turn % 4:
                    load_round(synced, options.rows, record)
                if engine is not None:
                    answers[engine.name] = analytic_round(engine, options, record)
            for query in workload.QUERIES:
                check(query, {name: answer[query.name] for name, answer in answers.items()})
        for turn in range(options.write_rounds):
            order = in_turn(durable, WRITE_ORDERS, turn)
            names = ", ".join(engine.name for engine in order)
            print(f"write round {turn + 1} of {options.write_rounds}: {names}", file=sys.stderr, flush=True)
            for engine in order:
                durable_round(engine, record)
    except (EngineError, AnswersDiffer, OSError, http.client.HTTPException) as error:
        print(f"bench: {type(error).__name__}: {error}", file=sys.stderr)
        return 1
    names = ("cdb", "QuestDB", "QuestDB, sync", "DuckDB")
    ordered = {measure: {n: by[n] for n in names if n in by} for measure, by in record.results.items()}
    document = {"host": host(), "rows": options.rows, "rounds": options.rounds, "repeats": options.repeats,
                "write_rounds": options.write_rounds, "warm_up_s": options.warm_up,
                "memory_mb": options.memory_mb, "results": ordered}  # fmt: skip
    print(tables(ordered), flush=True)
    options.out.write_text(json.dumps(document, indent=1) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
