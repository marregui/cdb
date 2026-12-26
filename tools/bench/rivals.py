"""TimescaleDB, InfluxDB and SQLite under the interface of engines.py.

TimescaleDB runs from its vendor's Docker image and is asked over PostgreSQL's protocol. InfluxDB 3 Core runs from its
unpacked distribution and is asked over HTTP. SQLite is a library, so it runs in a child process, as DuckDB does
(`python rivals.py <database file> <memory in MB> <threads>`, exit code 0 at the end of its input).

Needs three packages: pip install apsw==3.55.0.0 'psycopg[binary]==3.3.11' duckdb==2.0.1. SQLite is the one inside apsw.
"""

import json
import subprocess
import sys
import time
from collections.abc import Callable, Iterator, Sequence
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
from dataclasses import dataclass, field
from datetime import UTC, datetime
from itertools import batched
from pathlib import Path
from typing import TYPE_CHECKING

import workload
from engines import ASK_SECONDS, MEGABYTE, DuckDb, Engine, EngineError, HttpServer, answer_requests, resident_mb, shown

if TYPE_CHECKING:
    import apsw
    import psycopg

# InfluxDB refuses a request over 10 MB; the longest line here is about 150 bytes
LINES_A_REQUEST = 50_000
LOADERS = 8
FETCHED = 10_000


@dataclass(slots=True)
class TimescaleDb(Engine):
    """TimescaleDB in Docker, its data in a volume of its own, tuned by its image for the memory and processors given.

    Readings and events are hypertables of one chunk a day, turned into its column store once they are loaded.
    """

    image: str
    session: "psycopg.Connection | None" = field(default=None, init=False)
    group: Path | None = field(default=None, init=False)

    dialect = "timescaledb"
    symbol = "TEXT"
    json = "JSONB"
    long = "BIGINT"
    suffix = ""
    clean = (0,)

    @property
    def container(self) -> str:
        """The name of the container and of the volume with its data."""
        return f"cdb-bench-timescaledb-{self.setup.port}"

    def command(self) -> list[str]:
        """See Engine.command."""
        port = self.setup.port
        # on Linux without Docker's own network, whose proxy would add to every request; macOS has no other way in
        network = ["--network", "host"] if sys.platform == "linux" else ["-p", f"127.0.0.1:{port}:{port}"]
        return [
            "docker", "run", "--rm", "--name", self.container, "--shm-size", f"{self.setup.memory_mb}m",
            *network, "-e", f"PGPORT={self.setup.port}", "-v", f"{self.container}:/home/postgres/pgdata",
            "-v", f"{self.setup.files}:/files:ro", "-e", "POSTGRES_HOST_AUTH_METHOD=trust",
            "-e", f"TS_TUNE_MEMORY={self.setup.memory_mb}MB", "-e", f"TS_TUNE_NUM_CPUS={self.setup.threads}",
            "-e", "TIMESCALEDB_TELEMETRY=off", self.image,
        ]  # fmt: skip

    @property
    def target(self) -> str:
        """See Engine.target."""
        return f"postgres {self.setup.port}"

    def timed(self, sql: str) -> tuple[list[list[object]], float]:
        """See Engine.timed. The time ends with the last byte of the answer, before Python reads the rows."""
        import psycopg

        try:
            if self.session is None:
                self.session = postgres(self.setup.port)
            with self.session.cursor() as cursor:
                began = time.perf_counter()
                cursor.execute(sql)
                took = (time.perf_counter() - began) * 1000
                rows = cursor.fetchall() if cursor.description else []
        except psycopg.OperationalError as error:
            self.disconnect()
            raise EngineError(f"{self.name}: {error}") from error
        except psycopg.Error as error:
            raise EngineError(f"{self.name} refused {sql!r}: {error}") from error
        return [[shown(value) for value in row] for row in rows], took

    def start(self) -> float:
        """See Engine.start."""
        took = super(TimescaleDb, self).start()
        inspect = ["docker", "inspect", "--format", "{{.Id}}", self.container]
        done = subprocess.run(inspect, capture_output=True, text=True, encoding="utf-8", check=True, timeout=30)
        self.group = Path(f"/sys/fs/cgroup/system.slice/docker-{done.stdout.strip()}.scope/memory.stat")
        return took

    def stop(self) -> None:
        """See Engine.stop. Ends the container too: killing the docker command alone would leave it."""
        try:
            super(TimescaleDb, self).stop()
        finally:
            self._remove("rm", "--force")

    def _remove(self, *command: str) -> None:
        subprocess.run(["docker", *command, self.container], capture_output=True, check=False, timeout=120)

    def disconnect(self) -> None:
        """See Engine.disconnect."""
        if self.session is not None:
            self.session.close()
            self.session = None

    def create(self, table: str, columns: str) -> None:
        """See Engine.create."""
        columns = columns.replace("TIMESTAMP", "TIMESTAMPTZ NOT NULL").replace("DOUBLE", "DOUBLE PRECISION")
        super(TimescaleDb, self).create(table, columns)
        if table == "calibrations":
            # 30,000 rows, too few for a column store
            self.ask("CREATE INDEX ON calibrations (sensor, ts)")
            return
        self.ask(f"SELECT create_hypertable('{table}', by_range('ts', INTERVAL '1 day'))")
        self.ask(
            f"ALTER TABLE {table} SET (timescaledb.enable_columnstore, "
            "timescaledb.segmentby = 'sensor', timescaledb.orderby = 'ts')"
        )

    def load(self, table: str, rows: int) -> float:
        """See Engine.load. Holds the change into the column store and the statistics its planner needs."""
        began = time.perf_counter()
        for day in range(workload.DAYS):
            file = Path(workload.file_name(table, day)).with_suffix(".csv")
            self.ask(f"COPY {table} FROM '/files/{file}' (FORMAT csv)")
        if table != "calibrations":
            for (chunk,) in self.ask(f"SELECT c::text FROM show_chunks('{table}') c"):
                self.ask(f"CALL convert_to_columnstore('{chunk}')")
        self.ask(f"VACUUM ANALYZE {table}")
        self.settle(table, workload.rows_of(table, rows))
        return time.perf_counter() - began

    @contextmanager
    def sender(self) -> Iterator[Callable[[bytes], None]]:
        """See Engine.sender."""
        import psycopg

        with postgres(self.setup.port) as session:

            def send(body: bytes) -> None:
                try:
                    with session.cursor() as cursor, cursor.copy("COPY live FROM STDIN (FORMAT csv)") as copy:
                        copy.write(body)
                except psycopg.Error as error:
                    raise EngineError(f"{self.name} refused rows: {error}") from error

            yield send

    def encode(self, numbers: range, step: int) -> bytes:
        """See Engine.encode."""
        lines = (workload.csv_line(number, workload.START_MICROS + number * step) for number in numbers)
        return ("\n".join(lines) + "\n").encode()

    def resident_mb(self) -> tuple[float, float]:
        """See Engine.resident_mb. PostgreSQL is many processes that share memory: the container's is counted once."""
        return (0.0, 0.0) if self.group is None else group_mb(self.group)

    def disk_mb(self) -> float:
        """The space of the three tables and their indexes, without PostgreSQL's log."""
        rows = self.ask(
            "SELECT hypertable_size('readings') + hypertable_size('events') + pg_total_relation_size('calibrations')"
        )
        return int(str(rows[0][0])) / MEGABYTE

    def wipe(self) -> None:
        """See Engine.wipe. Also ends a container that an interrupted run left."""
        self._remove("rm", "--force")
        self._remove("volume", "rm", "--force")


def group_mb(stat: Path) -> tuple[float, float]:
    """A control group's resident memory and the part of it that maps files, in MB; zeros where there is none."""
    try:
        values = dict(row.split() for row in stat.read_text(encoding="utf-8").splitlines())
    except OSError:
        return 0.0, 0.0
    private, mapped, shared = (int(values[key]) / MEGABYTE for key in ("anon", "file_mapped", "shmem"))
    # shared memory is the server's own buffer, not a file the system could take back
    return private + mapped, max(0.0, mapped - shared)


def postgres(port: int) -> "psycopg.Connection":
    """A session on the server at `port`: each statement a transaction, ended after `ASK_SECONDS`, times in UTC."""
    import psycopg

    return psycopg.connect(
        f"host=127.0.0.1 port={port} user=postgres dbname=postgres connect_timeout=5 "
        f"options='-c TimeZone=UTC -c statement_timeout={ASK_SECONDS}s'",
        autocommit=True,
    )


@dataclass(slots=True)
class InfluxDb(HttpServer):
    """InfluxDB 3 Core from its unpacked distribution, its files in a local folder.

    Its limit of files a query may read is raised: by default it refuses a question about more than three days or so.
    """

    distribution: Path

    dialect = "influxdb"
    # a trace of 3.12.4's system calls shows no fsync, fdatasync or syncfs around the writes it answers
    synced = False
    clean = (0,)

    def command(self) -> list[str]:
        """See Engine.command."""
        # half of the memory for its queries, a quarter for its cache of files, a quarter for rows not yet in files
        half, quarter = (f"{self.setup.memory_mb // part}mb" for part in (2, 4))
        return [
            str(self.distribution / "influxdb3"), "serve", "--node-id", "bench", "--object-store", "file",
            "--data-dir", str(self.root), "--http-bind", f"127.0.0.1:{self.setup.port}", "--without-auth",
            "--query-file-limit", "1000000", "--exec-mem-pool-size", half,
            "--file-cache-size", quarter, "--force-snapshot-mem-size", quarter,
            "--num-datafusion-threads", str(self.setup.threads),
        ]  # fmt: skip

    @property
    def path(self) -> str:
        """See HttpServer.path."""
        return "/api/v3/write_lp?db=bench&precision=nanosecond&accept_partial=false"

    def ready(self) -> None:
        """See Engine.ready. Creates the database, unless it is there."""
        try:
            self._call("POST", "/api/v3/configure/database", {"db": "bench"})
        except EngineError:
            self.ask("SELECT 1")

    def timed(self, sql: str) -> tuple[list[list[object]], float]:
        """See Engine.timed."""
        body, took = self._call("POST", "/api/v3/query_sql", {"db": "bench", "format": "json", "q": sql})
        return [[_utc(value) for value in row.values()] for row in json.loads(body)], took

    def _call(self, method: str, path: str, body: dict[str, str] | None = None) -> tuple[bytes, float]:
        text = b"" if body is None else json.dumps(body).encode()
        return self.exchange(method, path, text, {"Content-Type": "application/json"})

    def create(self, table: str, columns: str) -> None:
        """Nothing: InfluxDB creates a table with the first row written to it."""

    def drop(self, table: str) -> None:
        """See Engine.drop."""
        self._call("DELETE", f"/api/v3/configure/table?db=bench&table={table}")

    def load(self, table: str, rows: int) -> float:
        """See Engine.load. It reads no files itself, so `LOADERS` clients send them as line protocol."""
        files = [(self.setup.files / workload.file_name(table, day)).with_suffix(".lp") for day in range(workload.DAYS)]
        began = time.perf_counter()
        with ThreadPoolExecutor(LOADERS) as pool:
            list(pool.map(self._send_file, files))
        self.settle(table, workload.rows_of(table, rows))
        return time.perf_counter() - began

    def _send_file(self, file: Path) -> None:
        with self.sender() as send, file.open("rb") as lines:
            for part in batched(lines, LINES_A_REQUEST, strict=False):
                send(b"".join(part))


def _utc(value: object) -> object:
    # the time's name is not known here, but no other text of the questions begins like one
    if isinstance(value, str) and value[4:5] == "-" and value[10:11] == "T":
        return shown(datetime.fromisoformat(value[:26]))
    return value


class Sqlite(DuckDb):
    """SQLite in a child process, one database file, each commit forced to the disk."""

    dialect = "sqlite"
    symbol = "TEXT"
    json = "BLOB"
    long = "INTEGER"

    def command(self) -> list[str]:
        """See Engine.command."""
        file = str(self.root / "bench.sqlite")
        return [sys.executable, str(Path(__file__)), file, str(self.setup.memory_mb), str(self.setup.threads)]

    def create(self, table: str, columns: str) -> None:
        """See Engine.create."""
        super().create(table, columns.replace("TIMESTAMP", "INTEGER"))

    def load(self, table: str, rows: int) -> float:
        """See Engine.load. Holds the two indexes its questions use, and the statistics its planner needs."""
        began = time.perf_counter()
        for day in range(workload.DAYS):
            self.ask(f"LOAD {table} {self.setup.files / workload.file_name(table, day)}")
        self.ask(f"CREATE INDEX {table}_sensor ON {table} (sensor, ts)")
        self.ask(f"CREATE INDEX {table}_ts ON {table} (ts)")
        self.ask("ANALYZE")
        self.settle(table, workload.rows_of(table, rows))
        return time.perf_counter() - began

    def insert_of(self, number: int) -> str:
        """See DuckDb.insert_of."""
        sensor, gateway, *numbers = workload.reading(number)
        at = workload.START_MICROS + number * 1000
        return f"INSERT INTO live VALUES ({at}, '{sensor}', '{gateway}', {', '.join(map(str, numbers))})"


def _time_of(value: object) -> object:
    # SQLite answers a time as the number it stored; only the readings' times are this large
    if isinstance(value, int) and value >= workload.START_MICROS:
        return shown(datetime.fromtimestamp(value // 1_000_000, UTC).replace(microsecond=value % 1_000_000))
    return value


def _load_sqlite(db: "apsw.Connection", table: str, file: str) -> None:
    # SQLite reads no Parquet: DuckDB's library reads it, and the rows go in as one transaction
    import duckdb

    names = {"readings": 6, "calibrations": 3, "events": 3}
    marks = ["?"] * names[table]
    if table == "events":
        marks[-1] = "jsonb(?)"
    with duckdb.connect() as reader, db:
        rows = reader.execute(f"SELECT * REPLACE (epoch_us(ts) AS ts) FROM read_parquet('{file}')")
        while part := rows.fetchmany(FETCHED):
            db.executemany(f"INSERT INTO {table} VALUES ({', '.join(marks)})", part)


def main(argv: Sequence[str] | None = None) -> int:
    """Answer statements from standard input on the SQLite file of the first argument, until the input ends."""
    argv = sys.argv[1:] if argv is None else argv
    import apsw

    db = apsw.Connection(argv[0])
    # the same promise as the others: a commit is on the disk before it is answered
    for setting in (
        "journal_mode = WAL", "synchronous = FULL", f"cache_size = -{int(argv[1]) * 1024 // 2}",
        "temp_store = MEMORY", f"threads = {argv[2]}",
    ):  # fmt: skip
        db.execute(f"PRAGMA {setting}").fetchall()

    def ask(sql: str) -> tuple[list[list[object]], float]:
        verb, _, rest = sql.partition(" ")
        if verb == "LOAD":
            _load_sqlite(db, *rest.split(" ", 1))
            return [], 0.0
        began = time.perf_counter()
        rows = db.execute(sql).fetchall()
        took = (time.perf_counter() - began) * 1000
        return [[_time_of(value) for value in row] for row in rows], took

    try:
        answer_requests(ask, apsw.Error)
    finally:
        db.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
