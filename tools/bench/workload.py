"""The benchmark's data and questions: one gateway's readings, calibrations and events, asked in six SQL dialects.

Imported by bench.py; `generate` needs DuckDB's package (pip install duckdb==2.0.1). Every generated number is a
multiple of 1/1024, so sums are exact in a double whatever order an engine adds them in, and the engines' answers can
be compared.
"""

import hashlib
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from types import MappingProxyType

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
        "Count, average, lowest and highest of each gateway",
        "SELECT gateway, count() n, avg(temperature) a, min(temperature) lo, max(temperature) hi "
        "FROM readings GROUP BY gateway ORDER BY gateway",
    ),
    _shared(
        "filter",
        "Count the rows that match two conditions",
        "SELECT count() n FROM readings WHERE status = 3 AND vibration > 9.5",
    ),
    _shared(
        "one-sensor",
        "Average of one sensor over 30 days",
        f"SELECT count() n, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}'",
    ),
    _shared(
        "sensor-day",
        "Hourly average of one sensor over one day",
        f"SELECT ts, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}' AND ts IN '{DAY}' SAMPLE BY 1h",
        f"SELECT date_trunc('hour', ts) t, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}' AND {ON_DAY} "
        "GROUP BY t ORDER BY t",
    ),
    _shared(
        "dashboard",
        "5-minute averages of each gateway over one day",
        f"SELECT ts, gateway, avg(temperature) a, max(vibration) m FROM readings WHERE ts IN '{DAY}' SAMPLE BY 5m "
        "ORDER BY ts, gateway",
        "SELECT time_bucket(INTERVAL 5 MINUTE, ts) t, gateway, avg(temperature) a, max(vibration) m FROM readings "
        f"WHERE {ON_DAY} GROUP BY t, gateway ORDER BY t, gateway",
    ),
    _shared(
        "month",
        "Hourly average of all sensors over 30 days",
        "SELECT ts, avg(temperature) a FROM readings SAMPLE BY 1h",
        "SELECT date_trunc('hour', ts) t, avg(temperature) a FROM readings GROUP BY t ORDER BY t",
    ),
    _shared(
        "sensor-days",
        "Highest value of each sensor on each day",
        "SELECT timestamp_floor('d', ts) d, sensor, max(vibration) m FROM readings GROUP BY d, sensor "
        "ORDER BY d, sensor",
        "SELECT date_trunc('day', ts) d, sensor, max(vibration) m FROM readings GROUP BY d, sensor ORDER BY d, sensor",
    ),
    _shared(
        "alarms",
        "The 10 sensors most often above a limit",
        "SELECT sensor, count() n FROM readings WHERE temperature > 99 GROUP BY sensor "
        "ORDER BY n DESC, sensor LIMIT 10",
    ),
    _shared(
        "newest",
        "The newest reading of every sensor",
        "SELECT sensor, ts, temperature FROM readings LATEST ON ts PARTITION BY sensor ORDER BY sensor",
        "SELECT sensor, max(ts) t, arg_max(temperature, ts) v FROM readings GROUP BY sensor ORDER BY sensor",
    ),
    _shared(
        "percentile",
        "The 99th percentile of each gateway",
        "SELECT gateway, approx_percentile(temperature, 0.99, 2) p FROM readings GROUP BY gateway ORDER BY gateway",
        "SELECT gateway, approx_quantile(temperature, 0.99) p FROM readings GROUP BY gateway ORDER BY gateway",
        tolerance=1e-2,
    ),
    _shared(
        "active",
        "How many sensors reported on each day",
        "SELECT ts, count_distinct(sensor) n FROM readings SAMPLE BY 1d",
        "SELECT date_trunc('day', ts) t, count(DISTINCT sensor) n FROM readings GROUP BY t ORDER BY t",
    ),
    Query(
        "calibrated",
        "Readings corrected by the calibration then in force",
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
        "Total change from one reading to the next, one day",
        "SELECT sum(abs(temperature - p)) s FROM (SELECT temperature, lag(temperature) OVER (PARTITION BY sensor "
        f"ORDER BY ts) p FROM readings WHERE ts IN '{DAY}')",
        "SELECT sum(abs(temperature - p)) s FROM (SELECT temperature, lag(temperature) OVER (PARTITION BY sensor "
        f"ORDER BY ts) p FROM readings WHERE {ON_DAY})",
    ),
    _shared(
        "top",
        "The 100 hottest readings",
        "SELECT ts, sensor, temperature FROM readings ORDER BY temperature DESC, ts, sensor LIMIT 100",
    ),
    Query(
        "json-group",
        "Count and sum by a field inside JSON",
        "SELECT doc ->> 'kind' k, count() n, sum(CAST(doc ->> 'level' AS LONG)) s FROM events GROUP BY k ORDER BY k",
        "SELECT json_extract(doc, '.kind') k, count() n, sum(json_extract(doc, '.level')::long) s FROM events "
        "GROUP BY k ORDER BY k",
        # two paths in one call, as DuckDB's documentation advises
        "SELECT l[1] k, count(*) n, sum(l[2]::BIGINT)::BIGINT s FROM "
        "(SELECT json_extract_string(doc, ['$.kind', '$.level']) l FROM events) GROUP BY k ORDER BY k",
    ),
    Query(
        "json-filter",
        "Count events by a nested field inside JSON",
        "SELECT count() n FROM events WHERE CAST(doc -> 'detail' ->> 'code' AS LONG) = 42",
        "SELECT count() n FROM events WHERE json_extract(doc, '.detail.code')::long = 42",
        "SELECT count(*) n FROM events WHERE (doc ->> '$.detail.code')::BIGINT = 42",
    ),
)


# The questions in the SQL of the other databases; None where the database has no way to ask. None of the three has a
# join on time, so a calibration is given its end, the start of the next one, and joined on the range between.
_RANGES = (
    "SELECT r.gateway, avg(r.temperature + c.offs) a FROM (SELECT sensor, {ts}, offs, "
    "lead({ts}, 1, {end}) OVER (PARTITION BY sensor ORDER BY {ts}) AS until FROM calibrations) c "
    "JOIN readings r ON r.sensor = c.sensor AND r.{ts} >= c.{ts} AND r.{ts} < c.until "
    "GROUP BY r.gateway ORDER BY r.gateway"
)
_STEPS = (
    "SELECT sum(abs(temperature - p)) s FROM (SELECT temperature, lag(temperature) OVER (PARTITION BY sensor "
    "ORDER BY {ts}) p FROM readings WHERE {on_day}) x"
)
_ALIKE = MappingProxyType({
    "fleet": "SELECT gateway, count(*) n, avg(temperature) a, min(temperature) lo, max(temperature) hi FROM readings "
    "GROUP BY gateway ORDER BY gateway",
    "filter": "SELECT count(*) n FROM readings WHERE status = 3 AND vibration > 9.5",
    "one-sensor": f"SELECT count(*) n, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}'",
    "alarms": "SELECT sensor, count(*) n FROM readings WHERE temperature > 99 GROUP BY sensor "
    "ORDER BY n DESC, sensor LIMIT 10",
})  # fmt: skip
_MICROS_OF_DAY = START_MICROS + 9 * DAY_MICROS
_MICROS_ON_DAY = f"ts >= {_MICROS_OF_DAY} AND ts < {_MICROS_OF_DAY + DAY_MICROS}"
_TIME_ON_DAY = f"time >= TIMESTAMP '{DAY}T00:00:00Z' AND time < TIMESTAMP '{NEXT_DAY}T00:00:00Z'"

OTHERS: Mapping[str, Mapping[str, str | None]] = MappingProxyType({
    "timescaledb": {
        **_ALIKE,
        "sensor-day": f"SELECT time_bucket('1 hour', ts) t, avg(temperature) a FROM readings WHERE sensor = '{SENSOR}' "
        f"AND {ON_DAY} GROUP BY t ORDER BY t",
        "dashboard": "SELECT time_bucket('5 minutes', ts) t, gateway, avg(temperature) a, max(vibration) m "
        f"FROM readings WHERE {ON_DAY} GROUP BY t, gateway ORDER BY t, gateway",
        "month": "SELECT time_bucket('1 hour', ts) t, avg(temperature) a FROM readings GROUP BY t ORDER BY t",
        "sensor-days": "SELECT time_bucket('1 day', ts) d, sensor, max(vibration) m FROM readings GROUP BY d, sensor "
        "ORDER BY d, sensor",
        "newest": "SELECT DISTINCT ON (sensor) sensor, ts, temperature FROM readings ORDER BY sensor, ts DESC",
        "percentile": "SELECT gateway, approx_percentile(0.99, tdigest(200, temperature)) p FROM readings "
        "GROUP BY gateway ORDER BY gateway",
        "active": "SELECT time_bucket('1 day', ts) t, count(DISTINCT sensor) n FROM readings GROUP BY t ORDER BY t",
        "calibrated": _RANGES.format(ts="ts", end="'infinity'::timestamptz"),
        "steps": _STEPS.format(ts="ts", on_day=ON_DAY),
        "top": "SELECT ts, sensor, temperature FROM readings ORDER BY temperature DESC, ts, sensor LIMIT 100",
        "json-group": "SELECT doc ->> 'kind' k, count(*) n, sum((doc ->> 'level')::bigint)::bigint s FROM events "
        "GROUP BY k ORDER BY k",
        "json-filter": "SELECT count(*) n FROM events WHERE (doc -> 'detail' ->> 'code')::bigint = 42",
    },
    "influxdb": {
        **_ALIKE,
        "sensor-day": "SELECT date_bin(INTERVAL '1 hour', time) t, avg(temperature) a FROM readings "
        f"WHERE sensor = '{SENSOR}' AND {_TIME_ON_DAY} GROUP BY t ORDER BY t",
        "dashboard": "SELECT date_bin(INTERVAL '5 minutes', time) t, gateway, avg(temperature) a, max(vibration) m "
        f"FROM readings WHERE {_TIME_ON_DAY} GROUP BY t, gateway ORDER BY t, gateway",
        "month": "SELECT date_bin(INTERVAL '1 hour', time) t, avg(temperature) a FROM readings GROUP BY t ORDER BY t",
        "sensor-days": "SELECT date_bin(INTERVAL '1 day', time) d, sensor, max(vibration) m FROM readings "
        "GROUP BY d, sensor ORDER BY d, sensor",
        "newest": "SELECT sensor, max(time) t, selector_last(temperature, time)['value'] v FROM readings "
        "GROUP BY sensor ORDER BY sensor",
        "percentile": "SELECT gateway, approx_percentile_cont(temperature, 0.99) p FROM readings "
        "GROUP BY gateway ORDER BY gateway",
        "active": "SELECT date_bin(INTERVAL '1 day', time) t, count(DISTINCT sensor) n FROM readings "
        "GROUP BY t ORDER BY t",
        "calibrated": _RANGES.format(ts="time", end="TIMESTAMP '2100-01-01T00:00:00Z'"),
        "steps": _STEPS.format(ts="time", on_day=_TIME_ON_DAY),
        "top": "SELECT time, sensor, temperature FROM readings ORDER BY temperature DESC, time, sensor LIMIT 100",
        # InfluxDB 3 Core has no functions that read JSON
        "json-group": None,
        "json-filter": None,
    },
    "sqlite": {
        **_ALIKE,
        # SQLite has no type for time: microseconds since 1970, as a whole number
        "sensor-day": "SELECT ts / 3600000000 * 3600000000 t, avg(temperature) a FROM readings "
        f"WHERE sensor = '{SENSOR}' AND {_MICROS_ON_DAY} GROUP BY t ORDER BY t",
        "dashboard": "SELECT ts / 300000000 * 300000000 t, gateway, avg(temperature) a, max(vibration) m "
        f"FROM readings WHERE {_MICROS_ON_DAY} GROUP BY t, gateway ORDER BY t, gateway",
        "month": "SELECT ts / 3600000000 * 3600000000 t, avg(temperature) a FROM readings GROUP BY t ORDER BY t",
        "sensor-days": f"SELECT ts / {DAY_MICROS} * {DAY_MICROS} d, sensor, max(vibration) m FROM readings "
        "GROUP BY d, sensor ORDER BY d, sensor",
        # beside max(ts), SQLite takes the other columns from the row that holds the maximum
        "newest": "SELECT sensor, max(ts) t, temperature FROM readings GROUP BY sensor ORDER BY sensor",
        "percentile": "SELECT gateway, percentile(temperature, 99) p FROM readings GROUP BY gateway ORDER BY gateway",
        "active": f"SELECT ts / {DAY_MICROS} * {DAY_MICROS} t, count(DISTINCT sensor) n FROM readings "
        "GROUP BY t ORDER BY t",
        "calibrated": _RANGES.format(ts="ts", end=2**62),
        "steps": _STEPS.format(ts="ts", on_day=_MICROS_ON_DAY),
        "top": "SELECT ts, sensor, temperature FROM readings ORDER BY temperature DESC, ts, sensor LIMIT 100",
        "json-group": "SELECT doc ->> '$.kind' k, count(*) n, sum(doc ->> '$.level') s FROM events "
        "GROUP BY k ORDER BY k",
        "json-filter": "SELECT count(*) n FROM events WHERE doc ->> '$.detail.code' = 42",
    },
})  # fmt: skip


def sql(query: Query, dialect: str) -> str | None:
    """The question in one database's SQL, or None where it has no way to ask it."""
    own = {"cdb": query.cdb, "questdb": query.questdb, "duckdb": query.duckdb}
    return own[dialect] if dialect in own else OTHERS[dialect][query.name]


def generate(folder: Path, rows: int) -> None:
    """Write the three tables, one file for each table and day, unless this code wrote them already.

    Each file comes as Parquet, as CSV for the databases that read no Parquet, and as line protocol for InfluxDB.
    """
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


# each table's rows in line protocol; a quote inside a text value needs a backslash
_NANOS = "|| ' ' || (epoch_us(ts) * 1000)::VARCHAR"
LINES = MappingProxyType({
    "readings": "'readings,sensor=' || sensor || ',gateway=' || gateway || ' temperature=' || temperature::VARCHAR || "
    f"',vibration=' || vibration::VARCHAR || ',status=' || status::VARCHAR || 'i' {_NANOS}",
    "calibrations": f"'calibrations,sensor=' || sensor || ' offs=' || offs::VARCHAR {_NANOS}",
    "events": f"""'events,sensor=' || sensor || ' doc="' || replace(doc, '"', '\\"') || '"' {_NANOS}""",
})  # fmt: skip


def _writer(execute: Callable[[str], object], folder: Path) -> Callable[[str, int, str], None]:
    def write(table: str, day: int, sql: str) -> None:
        parquet = folder / file_name(table, day)
        execute(f"COPY ({sql}) TO '{parquet}' (FORMAT parquet)")
        execute(f"COPY (SELECT * REPLACE (strftime(ts, '%Y-%m-%dT%H:%M:%S.%fZ') AS ts) FROM '{parquet}') "
                f"TO '{parquet.with_suffix('.csv')}' (FORMAT csv, HEADER false)")  # fmt: skip
        # a quote and an escape no line holds, so that each line is written as it is
        execute(f"COPY (SELECT {LINES[table]} FROM '{parquet}') TO '{parquet.with_suffix('.lp')}' "
                "(FORMAT csv, HEADER false, DELIMITER '\x01', QUOTE '', ESCAPE '')")  # fmt: skip

    return write


def file_name(table: str, day: int) -> str:
    """The Parquet file of `table` for the day numbered `day`."""
    return f"{table}-{day:02d}.parquet"


def rows_of(table: str, rows: int) -> int:
    """How many rows `generate` writes for `table` when asked for `rows` readings."""
    if table == "calibrations":
        return SENSORS * DAYS
    return (rows if table == "readings" else max(rows // 10, DAYS)) // DAYS * DAYS


def reading(number: int) -> tuple[str, str, float, float, int]:
    """The sensor, gateway, temperature, vibration and status of a written row."""
    temperature = number * 2_654_435_761 % 102_400 / 1024
    return f"s{number % SENSORS:04d}", f"g{number % GATEWAYS:02d}", temperature, temperature / 10, number % 4


def csv_line(number: int, micros: int) -> str:
    """One reading as CSV, its time in UTC."""
    at = datetime.fromtimestamp(micros // 1_000_000, UTC).strftime("%Y-%m-%dT%H:%M:%S")
    return f"{at}.{micros % 1_000_000:06d}Z,{','.join(map(str, reading(number)))}"


def line(number: int, micros: int) -> str:
    """One reading in line protocol."""
    sensor, gateway, temperature, vibration, status = reading(number)
    return (
        f"live,sensor={sensor},gateway={gateway} "
        f"temperature={temperature},vibration={vibration},status={status}i {micros * 1000}"
    )
