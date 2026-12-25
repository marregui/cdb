"""The benchmark's data and questions: one gateway's readings, calibrations and events, asked in three SQL dialects.

Imported by bench.py; `generate` needs DuckDB's package (pip install duckdb==2.0.1). Every generated number is a
multiple of 1/1024, so sums are exact in a double whatever order an engine adds them in, and the engines' answers can
be compared.
"""

import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

DAYS = 30
SENSORS = 1_000
GATEWAYS = 20
START_MICROS = 1_767_225_600_000_000  # 2026-01-01T00:00:00Z
DAY_MICROS = 86_400_000_000
DAY = "2026-01-10"
NEXT_DAY = "2026-01-11"
SENSOR = "s0042"
TABLES = ("readings", "calibrations", "events")

READINGS = "ts TIMESTAMP, sensor {symbol}, gateway {symbol}, temperature DOUBLE, vibration DOUBLE, status {long}"
CALIBRATIONS = "ts TIMESTAMP, sensor {symbol}, offs DOUBLE"
EVENTS = "ts TIMESTAMP, sensor {symbol}, doc {json}"


@dataclass(frozen=True, slots=True)
class Query:
    """One question. `tolerance` is the relative difference two engines' numbers may have."""

    name: str
    asks: str
    cdb: str
    questdb: str
    duckdb: str
    tolerance: float = 1e-9


def _shared(name: str, asks: str, sql: str, duckdb: str | None = None, tolerance: float = 1e-9) -> Query:
    """A question cdb and QuestDB spell alike, and DuckDB too when `duckdb` is None."""
    return Query(name, asks, sql, sql, sql.replace("count()", "count(*)") if duckdb is None else duckdb, tolerance)


ON_DAY = f"ts >= TIMESTAMP '{DAY}' AND ts < TIMESTAMP '{NEXT_DAY}'"

QUERIES = (
    _shared(
        "fleet",
        "count, average, minimum and maximum temperature of each gateway, all rows",
        "SELECT gateway, count() n, avg(temperature) a, min(temperature) lo, max(temperature) hi "
        "FROM readings GROUP BY gateway ORDER BY gateway",
    ),
    _shared(
        "filter",
        "count the rows of one status above a vibration, all rows",
        "SELECT count() n FROM readings WHERE status = 3 AND vibration > 9.5",
    ),
    _shared(
        "one-sensor",
        "count and average of one sensor over 30 days",
        f"SELECT count() n, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}'",
    ),
    _shared(
        "sensor-day",
        "one sensor's hourly average over one day",
        f"SELECT ts, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}' AND ts IN '{DAY}' SAMPLE BY 1h",
        f"SELECT date_trunc('hour', ts) t, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}' AND {ON_DAY} "
        "GROUP BY t ORDER BY t",
    ),
    _shared(
        "dashboard",
        "5-minute average and maximum of each gateway over one day",
        f"SELECT ts, gateway, avg(temperature) a, max(vibration) m FROM readings WHERE ts IN '{DAY}' SAMPLE BY 5m "
        "ORDER BY ts, gateway",
        "SELECT time_bucket(INTERVAL 5 MINUTE, ts) t, gateway, avg(temperature) a, max(vibration) m FROM readings "
        f"WHERE {ON_DAY} GROUP BY t, gateway ORDER BY t, gateway",
    ),
    _shared(
        "month",
        "hourly average of everything over 30 days",
        "SELECT ts, avg(temperature) a FROM readings SAMPLE BY 1h",
        "SELECT date_trunc('hour', ts) t, avg(temperature) a FROM readings GROUP BY t ORDER BY t",
    ),
    _shared(
        "sensor-days",
        "highest vibration of each sensor on each day",
        "SELECT timestamp_floor('d', ts) d, sensor, max(vibration) m FROM readings GROUP BY d, sensor "
        "ORDER BY d, sensor",
        "SELECT date_trunc('day', ts) d, sensor, max(vibration) m FROM readings GROUP BY d, sensor ORDER BY d, sensor",
    ),
    _shared(
        "alarms",
        "the 10 sensors with the most readings above a limit",
        "SELECT sensor, count() n FROM readings WHERE temperature > 99 GROUP BY sensor "
        "ORDER BY n DESC, sensor LIMIT 10",
    ),
    _shared(
        "newest",
        "the newest reading of every sensor",
        "SELECT sensor, ts, temperature FROM readings LATEST ON ts PARTITION BY sensor ORDER BY sensor",
        "SELECT sensor, max(ts) t, arg_max(temperature, ts) v FROM readings GROUP BY sensor ORDER BY sensor",
    ),
    _shared(
        "percentile",
        "approximate 99th percentile of each gateway",
        "SELECT gateway, approx_percentile(temperature, 0.99, 2) p FROM readings GROUP BY gateway ORDER BY gateway",
        "SELECT gateway, approx_quantile(temperature, 0.99) p FROM readings GROUP BY gateway ORDER BY gateway",
        tolerance=1e-2,
    ),
    _shared(
        "active",
        "sensors seen on each day",
        "SELECT ts, count_distinct(sensor) n FROM readings SAMPLE BY 1d",
        "SELECT date_trunc('day', ts) t, count(DISTINCT sensor) n FROM readings GROUP BY t ORDER BY t",
    ),
    Query(
        "calibrated",
        "average of each gateway, each reading corrected by the calibration in force at its time",
        "SELECT r.gateway, avg(r.temperature + c.offs) a FROM readings r ASOF JOIN calibrations c ON (sensor) "
        "GROUP BY r.gateway ORDER BY r.gateway",
        # QuestDB's fastest of its join hints here: 0.05 s on a million rows, 3.6 s without one
        "SELECT /*+ asof_linear(r c) */ r.gateway, avg(r.temperature + c.offs) a FROM readings r "
        "ASOF JOIN calibrations c ON (sensor) GROUP BY r.gateway ORDER BY r.gateway",
        "SELECT r.gateway, avg(r.temperature + c.offs) a FROM readings r ASOF LEFT JOIN calibrations c "
        "ON r.sensor = c.sensor AND r.ts >= c.ts GROUP BY r.gateway ORDER BY r.gateway",
    ),
    _shared(
        "steps",
        "sum of the jumps between one reading and the next of each sensor, one day",
        "SELECT sum(abs(temperature - p)) s FROM (SELECT temperature, lag(temperature) OVER (PARTITION BY sensor "
        f"ORDER BY ts) p FROM readings WHERE ts IN '{DAY}')",
        "SELECT sum(abs(temperature - p)) s FROM (SELECT temperature, lag(temperature) OVER (PARTITION BY sensor "
        f"ORDER BY ts) p FROM readings WHERE {ON_DAY})",
    ),
    _shared(
        "top",
        "the 100 hottest readings",
        "SELECT ts, sensor, temperature FROM readings ORDER BY temperature DESC, ts, sensor LIMIT 100",
    ),
    Query(
        "json-group",
        "events and summed level of each kind, read from the JSON document",
        "SELECT doc ->> 'kind' k, count() n, sum(CAST(doc ->> 'level' AS LONG)) s FROM events GROUP BY k ORDER BY k",
        "SELECT json_extract(doc, '.kind') k, count() n, sum(json_extract(doc, '.level')::long) s FROM events "
        "GROUP BY k ORDER BY k",
        # two paths in one call, as DuckDB's documentation advises
        "SELECT l[1] k, count(*) n, sum(l[2]::BIGINT)::BIGINT s FROM "
        "(SELECT json_extract_string(doc, ['$.kind', '$.level']) l FROM events) GROUP BY k ORDER BY k",
    ),
    Query(
        "json-filter",
        "count the events with one nested code",
        "SELECT count() n FROM events WHERE CAST(doc -> 'detail' ->> 'code' AS LONG) = 42",
        "SELECT count() n FROM events WHERE json_extract(doc, '.detail.code')::long = 42",
        "SELECT count(*) n FROM events WHERE (doc ->> '$.detail.code')::BIGINT = 42",
    ),
)


def generate(folder: Path, rows: int) -> None:
    """Write the three tables as Parquet, one file for each table and day, unless this code wrote them already."""
    done = folder / "done"
    version = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    if done.exists() and done.read_text(encoding="utf-8") == version:
        return
    done.unlink(missing_ok=True)
    import duckdb

    folder.mkdir(parents=True, exist_ok=True)
    events = max(rows // 10, DAYS)
    with duckdb.connect() as db:
        db.execute("SET TimeZone = 'UTC'")
        write = _writer(db.execute, folder)
        for day in range(DAYS):
            midnight = START_MICROS + day * DAY_MICROS
            each = rows // DAYS
            first = day * each
            write(
                "readings",
                day,
                f"SELECT make_timestamp({midnight} + i * {DAY_MICROS} // {each}) ts, "
                f"'s' || lpad(((i + {first}) % {SENSORS})::VARCHAR, 4, '0') sensor, "
                f"'g' || lpad(((i + {first}) % {GATEWAYS})::VARCHAR, 2, '0') gateway, "
                f"(((i + {first}) * 2654435761) % 4294967296 % 102400) / 1024.0::DOUBLE temperature, "
                f"(((i + {first}) * 1597334677) % 4294967296 % 10240) / 1024.0::DOUBLE vibration, "
                f"(((i + {first}) * 69069) % 4294967296 // 1048576 % 4)::BIGINT status FROM range({each}) t(i)",
            )
            write(
                "calibrations",
                day,
                f"SELECT make_timestamp({midnight} + s * 1000000) ts, 's' || lpad(s::VARCHAR, 4, '0') sensor, "
                f"(({day} * 31 + s * 17) % 64) / 64.0::DOUBLE offs FROM range({SENSORS}) t(s)",
            )
            each = events // DAYS
            first = day * each
            write(
                "events",
                day,
                f"SELECT make_timestamp({midnight} + i * {DAY_MICROS} // {each}) ts, "
                f"'s' || lpad(((i + {first}) % {SENSORS})::VARCHAR, 4, '0') sensor, "
                f"'{{\"kind\":\"k' || ((i + {first}) % 7) || '\",\"level\":' || ((i + {first}) % 10) || "
                f"',\"detail\":{{\"code\":' || ((i + {first}) % 97) || ',\"text\":\"event number ' || (i + {first}) || "
                f"'\"}}}}' doc FROM range({each}) t(i)",
            )
    done.write_text(version, encoding="utf-8")


def _writer(execute: Callable[[str], object], folder: Path) -> Callable[[str, int, str], None]:
    def write(table: str, day: int, sql: str) -> None:
        execute(f"COPY ({sql}) TO '{folder / file_name(table, day)}' (FORMAT parquet)")

    return write


def file_name(table: str, day: int) -> str:
    """The Parquet file of `table` for the day numbered `day`."""
    return f"{table}-{day:02d}.parquet"


def rows_of(table: str, rows: int) -> int:
    """How many rows `generate` writes for `table` when asked for `rows` readings."""
    if table == "calibrations":
        return SENSORS * DAYS
    return (rows if table == "readings" else max(rows // 10, DAYS)) // DAYS * DAYS


def line(number: int, micros: int) -> str:
    """One reading in line protocol."""
    temperature = number * 2_654_435_761 % 102_400 / 1024
    return (
        f"live,sensor=s{number % SENSORS:04d},gateway=g{number % GATEWAYS:02d} "
        f"temperature={temperature},vibration={temperature / 10},status={number % 4}i {micros * 1000}"
    )
