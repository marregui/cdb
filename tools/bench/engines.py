"""The three databases under one interface: start, ask, load, stop, and the memory and disk they take.

cdb and QuestDB are servers asked over HTTP. DuckDB is a library, so it runs in a child process that answers one JSON
line for each JSON line it is sent (`python engines.py <database file> <memory in MB> <threads>`). A server's time ends
with the last byte of its JSON answer, before Python parses it; DuckDB's holds the statement and fetching its rows as
Python objects.

DuckDB runs with the package `duckdb`: pip install duckdb==2.0.1.
"""

import http.client
import json
import os
import select
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from abc import ABC, abstractmethod
from collections.abc import Iterable, Mapping, Sequence
from contextlib import suppress
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from stat import S_ISREG
from typing import IO

import workload

START_SECONDS = 120
STOP_SECONDS = 300
ASK_SECONDS = 900
SAMPLE_SECONDS = 0.1
# a server may close a connection that is idle for longer; cdb does so within 40 s
IDLE_SECONDS = 5
MEGABYTE = 1024 * 1024

QUESTDB_MODULE = (
    "-XX:+UnlockExperimentalVMOptions",
    "-XX:+AlwaysPreTouch",
    "-XX:+UseParallelGC",
    "--add-opens=java.base/java.lang=io.questdb",
    "--add-opens=java.base/java.lang.reflect=io.questdb",
    "--add-opens=java.base/java.nio=io.questdb",
    "--add-opens=java.base/java.time.zone=io.questdb",
    "--add-exports=java.base/jdk.internal.vm=io.questdb",
)


class EngineError(Exception):
    """An engine that did not start, or refused a statement."""


@dataclass(frozen=True, slots=True)
class Setup:
    """What every engine is given: its files, the shared Parquet folder, and the machine's share."""

    home: Path
    files: Path
    memory_mb: int
    threads: int
    port: int


def resident_mb(pid: int) -> tuple[float, float]:
    """The process's resident memory and the part of it that maps files, in MB; the second is 0 where unknown."""
    status = Path(f"/proc/{pid}/status")
    if status.exists():
        with suppress(OSError):
            values = dict(row.split(":", 1) for row in status.read_text(encoding="utf-8").splitlines() if ":" in row)
            total, mapped = (int(values.get(key, "0 kB").split()[0]) / 1024 for key in ("VmRSS", "RssFile"))
            return total, mapped
    ps = ["ps", "-o", "rss=", "-p", str(pid)]
    done = subprocess.run(ps, capture_output=True, text=True, encoding="utf-8", check=False, timeout=10)
    return (int(done.stdout) / 1024 if done.stdout.strip() else 0.0), 0.0


def blocks_mb(folders: Iterable[Path]) -> float:
    """The disk space allocated to the files under `folders`, in MB; a file with two names counts once."""
    blocks = {}
    for folder in folders:
        for file in folder.rglob("*"):
            # a running engine may delete a file after it is listed
            with suppress(FileNotFoundError):
                stat = file.stat()
                if S_ISREG(stat.st_mode):
                    blocks[stat.st_dev, stat.st_ino] = stat.st_blocks
    return sum(blocks.values()) * 512 / MEGABYTE


class Sampler:
    """Reads a process's memory every `SAMPLE_SECONDS` from start to stop and keeps the peaks."""

    def __init__(self, pid: int) -> None:
        self.peak_mb = 0.0
        self.peak_unmapped_mb = 0.0
        self._pid = pid
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name=f"memory-{pid}", daemon=True)
        self._thread.start()

    def _run(self) -> None:
        while not self._stop.wait(SAMPLE_SECONDS):
            total, mapped = resident_mb(self._pid)
            self.peak_mb = max(self.peak_mb, total)
            self.peak_unmapped_mb = max(self.peak_unmapped_mb, total - mapped)

    def stop(self) -> None:
        """End the sampling; the peaks stay."""
        self._stop.set()
        self._thread.join(timeout=10)


@dataclass(slots=True)
class Engine(ABC):
    """One database on one data folder. `name` is its column in the results."""

    name: str
    setup: Setup
    process: subprocess.Popen[str] | None = field(default=None, init=False)
    connection: http.client.HTTPConnection | None = field(default=None, init=False)
    answered: float = field(default=0.0, init=False)

    symbol = "SYMBOL"
    json = "VARCHAR"
    long = "LONG"
    suffix = " TIMESTAMP(ts) PARTITION BY DAY"
    # whether a client can send it rows over the network
    serves = True
    # its exit codes after a stop it was asked for: Java ends a SIGTERM with 143
    clean = (0, 143)

    @property
    def root(self) -> Path:
        """The folder with the engine's data."""
        return self.setup.home / self.name

    @abstractmethod
    def command(self) -> list[str]:
        """The command that starts the engine."""

    @abstractmethod
    def timed(self, sql: str) -> tuple[list[list[object]], float]:
        """Run one statement; return its rows and its milliseconds. Raise EngineError when it is refused."""

    def ask(self, sql: str) -> list[list[object]]:
        """Run one statement and return its rows; raise EngineError when it is refused."""
        return self.timed(sql)[0]

    def environment(self) -> Mapping[str, str]:
        """Variables added to the engine's environment."""
        return {}

    def start(self) -> float:
        """Start the engine and return the seconds until it answers `SELECT 1`."""
        with socket.socket() as probe:
            if self.serves and probe.connect_ex(("127.0.0.1", self.setup.port)) == 0:
                raise EngineError(f"port {self.setup.port} is taken, so another server would be measured")
        self.root.mkdir(parents=True, exist_ok=True)
        began = time.perf_counter()
        with (self.setup.home / f"{self.name}.log").open("a", encoding="utf-8") as log:
            self.process = self._spawn(log)
        while True:
            try:
                self.ask("SELECT 1")
                return time.perf_counter() - began
            except (EngineError, OSError, http.client.HTTPException):
                if self.process.poll() is not None or time.perf_counter() - began > START_SECONDS:
                    raise EngineError(f"{self.name} did not start; see {self.setup.home / self.name}.log") from None
                time.sleep(0.005)

    def _spawn(self, log: IO[str]) -> subprocess.Popen[str]:
        return subprocess.Popen(
            self.command(),
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=log,
            text=True,
            encoding="utf-8",
            env={**os.environ, **self.environment()},
        )

    def stop(self) -> None:
        """Ask the engine to end and wait, past `STOP_SECONDS` kill it; raise EngineError unless it ended well."""
        self.disconnect()
        if self.process is None:
            return
        process, self.process = self.process, None
        self._end(process)
        try:
            process.wait(timeout=STOP_SECONDS)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=STOP_SECONDS)
            raise EngineError(f"{self.name} did not stop within {STOP_SECONDS} s and was killed") from None
        if process.returncode not in self.clean:
            raise EngineError(f"{self.name} ended with exit code {process.returncode}")

    def _end(self, process: subprocess.Popen[str]) -> None:
        process.terminate()

    def disconnect(self) -> None:
        """Close the connection, if there is one; the next statement opens another."""
        if self.connection is not None:
            self.connection.close()
            self.connection = None

    def wipe(self) -> None:
        """Delete the engine's data; it must be stopped."""
        shutil.rmtree(self.root, ignore_errors=True)

    @property
    def pid(self) -> int:
        """The running engine's process id."""
        if self.process is None:
            raise EngineError(f"{self.name} is not running")
        return self.process.pid

    def create(self, table: str, columns: str) -> None:
        """Create `table`; `columns` holds placeholders for the types the engines name differently."""
        typed = columns.format(symbol=self.symbol, long=self.long, json=self.json)
        self.ask(f"CREATE TABLE {table} ({typed}){self.suffix}")

    def source(self, file: str) -> str:
        """How this engine names a Parquet file of the shared folder."""
        return f"read_parquet('{file}')"

    def load(self, table: str, rows: int) -> float:
        """Load the table's Parquet files, one statement a day, and return the seconds until every row is readable."""
        began = time.perf_counter()
        for day in range(workload.DAYS):
            self.ask(f"INSERT INTO {table} SELECT * FROM {self.source(workload.file_name(table, day))}")
        self.settle(table, workload.rows_of(table, rows))
        return time.perf_counter() - began

    def settle(self, table: str, rows: int) -> None:
        """Wait until `table` shows `rows` rows; raise EngineError when it does not within `ASK_SECONDS`."""
        deadline = time.monotonic() + ASK_SECONDS
        while (seen := self.count(table)) != rows:
            if time.monotonic() > deadline or seen > rows:
                raise EngineError(f"{self.name}: {table} shows {seen} rows of {rows}")
            time.sleep(0.005)

    def count(self, table: str) -> int:
        """The rows of `table` a query sees now."""
        return int(str(self.ask(f"SELECT count(*) FROM {table}")[0][0]))

    def disk_mb(self) -> float:
        """The space the engine's data takes on the disk, in MB, as allocated blocks."""
        return blocks_mb([self.root])


class _Server(Engine):
    """A database asked over HTTP with `GET /exec?query=`, on one connection that stays open."""

    def timed(self, sql: str) -> tuple[list[list[object]], float]:
        """See Engine.timed."""
        if time.monotonic() - self.answered > IDLE_SECONDS:
            self.disconnect()
        try:
            if self.connection is None:
                self.connection = http.client.HTTPConnection("127.0.0.1", self.setup.port, timeout=ASK_SECONDS)
                self.connection.connect()
            began = time.perf_counter()
            self.connection.request("GET", f"/exec?{urllib.parse.urlencode({'query': sql})}")
            response = self.connection.getresponse()
            body = response.read()
            took = (time.perf_counter() - began) * 1000
        except (OSError, http.client.HTTPException):
            self.disconnect()
            raise
        self.answered = time.monotonic()
        if response.status != 200:
            raise EngineError(f"{self.name} refused {sql!r}: {body[:500]!r}")
        return json.loads(body).get("dataset", []), took


@dataclass(slots=True)
class Cdb(_Server):
    """cdb with its defaults: every commit is on the disk before it is answered."""

    java: str
    jar: Path

    json = "JSON"

    def command(self) -> list[str]:
        """See Engine.command."""
        # three quarters of the memory for the Java heap, the rest for the rows of a commit, outside it
        return [
            self.java, f"-Xmx{self.setup.memory_mb * 3 // 4}m", "--enable-native-access=ALL-UNNAMED",
            "-cp", str(self.jar),
            "dev.marregui.cdb.CdbServe", str(self.root), str(self.setup.port), "--files-dir", str(self.setup.files),
        ]  # fmt: skip


@dataclass(slots=True)
class QuestDb(_Server):
    """QuestDB from its unpacked distribution, started as its own script starts it.

    A distribution with a Java runtime uses it, else `java`. `sync` makes a commit reach the disk before it is answered.
    """

    java: str
    distribution: Path
    sync: bool = False

    def command(self) -> list[str]:
        """See Engine.command."""
        own = self.distribution / "bin" / "java"
        java = [str(own)] if own.exists() else [self.java, "-p", str(self.distribution / "questdb.jar")]
        # a quarter of the memory for the Java heap, the rest for the native memory QuestDB works in
        return [
            *java, f"-Xmx{self.setup.memory_mb // 4}m", *QUESTDB_MODULE,
            "-m", "io.questdb/io.questdb.ServerMain", "-d", str(self.root),
        ]  # fmt: skip

    def environment(self) -> Mapping[str, str]:
        """See Engine.environment."""
        port = self.setup.port
        jemalloc = self.distribution / "bin" / "libjemalloc.so"
        return {
            "QDB_HTTP_BIND_TO": f"127.0.0.1:{port}",
            "QDB_HTTP_MIN_ENABLED": "false",
            "QDB_PG_NET_BIND_TO": f"127.0.0.1:{port + 1}",
            "QDB_LINE_TCP_NET_BIND_TO": f"127.0.0.1:{port + 2}",
            "QDB_TELEMETRY_ENABLED": "false",
            "QDB_CAIRO_SQL_COPY_ROOT": str(self.setup.files),
            "QDB_RAM_USAGE_LIMIT_BYTES": str(self.setup.memory_mb * 3 // 4 * MEGABYTE),
            "QDB_CAIRO_COMMIT_MODE": "sync" if self.sync else "nosync",
            **({"LD_PRELOAD": str(jemalloc)} if jemalloc.exists() else {}),
        }

    def disk_mb(self) -> float:
        """The space of the three tables once the write-ahead log they no longer need is deleted.

        QuestDB deletes it in the background, every 30 s by default. The folder also holds its web console: left out.
        """
        folders = [folder for table in workload.TABLES for folder in (self.root / "db").glob(f"{table}*")]
        deadline = time.monotonic() + ASK_SECONDS
        while any(any(folder.glob("wal*/*")) for folder in folders):
            if time.monotonic() > deadline:
                raise EngineError(f"{self.name} did not delete its applied write-ahead log")
            time.sleep(1)
        return blocks_mb(folders)


class DuckDb(Engine):
    """DuckDB in a child process, one database file."""

    symbol = "VARCHAR"
    json = "JSON"
    long = "BIGINT"
    suffix = ""
    serves = False
    clean = (0,)

    def command(self) -> list[str]:
        """See Engine.command."""
        file = str(self.root / "bench.duckdb")
        return [sys.executable, str(Path(__file__)), file, str(self.setup.memory_mb), str(self.setup.threads)]

    def _spawn(self, log: IO[str]) -> subprocess.Popen[str]:
        return subprocess.Popen(
            self.command(),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=log,
            text=True,
            encoding="utf-8",
        )

    def timed(self, sql: str) -> tuple[list[list[object]], float]:
        """See Engine.timed."""
        process = self.process
        if process is None or process.stdin is None or process.stdout is None:
            raise EngineError("duckdb is not running")
        process.stdin.write(json.dumps(sql) + "\n")
        process.stdin.flush()
        answer = json.loads(self._line(process, sql))
        if "error" in answer:
            raise EngineError(f"duckdb refused {sql!r}: {answer['error']}")
        return answer["rows"], answer["ms"]

    def _line(self, process: subprocess.Popen[str], sql: str) -> bytes:
        # read from the pipe itself: the reader's own buffer would hide from select what it already took
        deadline = time.monotonic() + ASK_SECONDS
        parts = [b""]
        while not parts[-1].endswith(b"\n"):
            if not select.select([process.stdout], [], [], max(0.0, deadline - time.monotonic()))[0]:
                process.kill()
                raise EngineError(f"duckdb did not answer {sql!r} within {ASK_SECONDS} s and was killed")
            parts.append(os.read(process.stdout.fileno(), MEGABYTE))
            if not parts[-1]:
                raise EngineError(f"duckdb ended at {sql!r}")
        return b"".join(parts)

    def source(self, file: str) -> str:
        """See Engine.source."""
        return f"read_parquet('{self.setup.files / file}')"

    def _end(self, process: subprocess.Popen[str]) -> None:
        # the end of its input closes the database, which writes its log into the file
        with suppress(BrokenPipeError):
            process.stdin.close()


def _shown(value: object) -> object:
    if isinstance(value, datetime):
        return value.strftime("%Y-%m-%dT%H:%M:%S.%fZ")
    return value


def serve_duckdb(argv: Sequence[str]) -> int:
    """Answer statements from standard input on the database file `argv[0]`, until the input ends."""
    import duckdb

    with duckdb.connect(argv[0]) as db:
        db.execute("SET TimeZone = 'UTC'")
        db.execute(f"SET memory_limit = '{argv[1]}MiB'")
        db.execute(f"SET threads = {argv[2]}")
        for request in sys.stdin:
            try:
                sql = json.loads(request)
                began = time.perf_counter()
                rows = db.execute(sql).fetchall()
                took = (time.perf_counter() - began) * 1000
                answer: dict[str, object] = {"rows": [[_shown(value) for value in row] for row in rows], "ms": took}
            except duckdb.Error as error:
                answer = {"error": str(error)}
            sys.stdout.write(json.dumps(answer) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    sys.exit(serve_duckdb(sys.argv[1:]))
