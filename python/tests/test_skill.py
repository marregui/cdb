"""The statements of `skills/cdb/SKILL.md`, run on a server: its examples give the rows it shows, and what it calls
refused is refused."""

import json
import re
import urllib.error
from pathlib import Path

from conftest import Server

SKILL = (Path(__file__).resolve().parents[2] / "skills/cdb/SKILL.md").read_text(encoding="utf-8")
# a statement, and the rows shown under it when there are any
EXAMPLE = re.compile(r"^```sql\n(.*?)^```\n(?:\n```text\n(.*?)^```\n)?", re.MULTILINE | re.DOTALL)
CODE = re.compile(r"`([^`]+)`")
WORD = re.compile(r"\w{2,}")
CALL = re.compile(r"(\w+)\(")
# one statement or more for each row of the table in section 2, in its order, and what the refusal says
REFUSED = {
    "SELECT sum(temp) OVER (ORDER BY ts ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM rooms": "found=ROWS",
    "SELECT sum(temp) OVER (ORDER BY ts RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) FROM rooms": "found=RANGE",
    "SELECT rank() OVER (ORDER BY ts) FROM rooms": "function=rank",
    "SELECT dense_rank() OVER (ORDER BY ts) FROM rooms": "function=dense_rank",
    "SELECT ntile(4) OVER (ORDER BY ts) FROM rooms": "function=ntile",
    "SELECT room FROM rooms QUALIFY row_number() OVER (PARTITION BY room ORDER BY ts) = 1": "found=row_number",
    "SELECT DISTINCT ON (room) room, ts FROM rooms": "function=on",
    "SELECT room, count(), row_number() OVER (ORDER BY room) FROM rooms GROUP BY room":
        "cannot mix window functions with aggregates",
    "SELECT room, row_number() OVER (ORDER BY count()) FROM rooms GROUP BY room":
        "cannot mix window functions with aggregates",
    "SELECT row_number() OVER (ORDER BY temp * 2) FROM rooms": "cannot order window by expression",
    "SELECT * FROM rooms LATEST ON dateadd('h', 1, ts) PARTITION BY room": "found=(",
    "SELECT count(*) FILTER (WHERE temp > 20) FROM rooms": "found=(",
    "SELECT room, count() AS n FROM rooms GROUP BY room HAVING n > 1": "column=n",
    "SELECT ts FROM rooms WHERE temp > (SELECT avg(temp) FROM rooms)": "cannot plan unsupported scalar subquery",
    "SELECT room FROM settings s WHERE EXISTS (SELECT 1 FROM rooms r WHERE r.room = s.room)": "found=SELECT",
    "SELECT ts FROM rooms r WHERE room IN (SELECT room FROM settings s WHERE s.ts = r.ts)": "column=r.ts",
    "SELECT room IN (SELECT room FROM settings) FROM rooms": "cannot plan unsupported IN subquery",
    "SELECT ts FROM rooms WHERE (ts, room) IN (SELECT ts, room FROM settings)": "unexpected token",
    "SELECT r.ts FROM rooms r RIGHT JOIN settings s ON r.room = s.room": "found=RIGHT",
    "SELECT r.ts FROM rooms r FULL JOIN settings s ON r.room = s.room": "found=FULL",
    "SELECT r.ts FROM rooms r, settings s": "unexpected token",
    "SELECT r.ts FROM rooms r JOIN settings s USING (room)": "found=USING",
    "SELECT r.ts FROM rooms r CROSS JOIN LATERAL (SELECT target FROM settings s WHERE s.room = r.room) x":
        "found=SELECT",
    "SELECT ts FROM rooms WHERE ts > now() - INTERVAL '1 hour'": "found=1 hour",
    "SELECT CURRENT_TIMESTAMP": "column=CURRENT_TIMESTAMP",
    "SELECT TIMESTAMP '2026-06-01'": "found=2026-06-01",
    "SELECT extract(hour FROM ts) FROM rooms": "found=FROM",
    "SELECT day(ts) FROM rooms": "function=day",
    "SELECT time_bucket('1 hour', ts) FROM rooms": "function=time_bucket",
    "SELECT minute(ts) FROM rooms": "function=minute",
    "SELECT date_part('hour', ts) FROM rooms": "function=date_part",
    "SELECT ts AT TIME ZONE 'Europe/Madrid' FROM rooms": "found=TIME",
    "SELECT to_timezone(ts, 'Europe/Madrid') FROM rooms": "function=to_timezone",
    "INSERT INTO settings VALUES (now(), 'hall', 1.0) ON CONFLICT DO NOTHING": "found=ON",
    "UPDATE rooms SET temp = s.target FROM settings s WHERE s.room = rooms.room": "found=FROM",
    "SELECT * FROM generate_series(1, 3)": "function=generate_series",
    "SELECT corr(temp, people) FROM rooms": "function=corr",
    "SELECT median(temp) FROM rooms": "function=median",
    "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY temp) FROM rooms": "found=(",
    "SELECT greatest(1, 2)": "function=greatest",
    "SELECT least(1, 2)": "function=least",
    "SELECT nullif(1, 2)": "function=nullif",
    "SELECT if(true, 1, 2)": "function=if",
    "SELECT sqrt(4.0)": "function=sqrt",
    "SELECT power(2.0, 2.0)": "function=power",
    "SELECT ln(2.0)": "function=ln",
    "SELECT exp(2.0)": "function=exp",
    "SELECT trim(' a ')": "function=trim",
    "SELECT position('a', 'ba')": 'function=position',
    "SELECT string_agg(room, ',') FROM rooms": "function=string_agg",
    "SELECT sum(DISTINCT temp) FROM rooms": "function=sum",
    "SELECT ts, avg(temp) FROM rooms SAMPLE BY 1w": "found=w",
    "SELECT ts, avg(temp) FROM rooms SAMPLE BY 1h ALIGN TO FIRST OBSERVATION":
        "cannot sample ALIGN TO FIRST OBSERVATION, only ALIGN TO CALENDAR",
    "CREATE TABLE copy AS SELECT * FROM rooms": "found=AS",
    "CREATE VIEW v AS SELECT * FROM rooms": "found=VIEW",
    "COPY rooms FROM 'rooms.csv'": "found=FROM",
    "INSERT INTO settings (ts, room) VALUES (now(), 'hall') RETURNING ts": "found=RETURNING",
    "SELECT 1; SELECT 2": "found=SELECT",
    "WITH RECURSIVE t AS (SELECT 1 AS x) SELECT x FROM t": "found=t",
    "CREATE INDEX i ON rooms (room)": "found=INDEX",
}
# statements the text gives in a sentence or in a cell
TAKEN = (
    "SELECT count(DISTINCT room), percentile_cont(temp, 0.5), sum(people)::DOUBLE / count() FROM rooms",
    "SELECT (avg(temp * people) - avg(temp) * avg(people)) / (stddev_pop(temp) * stddev_pop(people)) FROM rooms",
    "SELECT r.ts FROM rooms r CROSS JOIN (SELECT avg(temp) AS a FROM rooms) m WHERE r.temp > m.a",
    "SELECT room, count() FROM rooms WHERE room NOT IN (SELECT room FROM settings) GROUP BY room HAVING count() > 1",
    "SELECT timestamp_floor('w', ts) AS w, avg(temp) FROM rooms GROUP BY w",
    "SELECT ts FROM rooms ORDER BY ts LIMIT 2, 5",
    "SELECT ts FROM rooms LIMIT -5",
    "SELECT ts FROM rooms LIMIT 5 OFFSET 10",
    "SELECT ts FROM rooms ORDER BY temp DESC NULLS LAST",
    "SELECT ts, floor(temp)::LONG, concat(room, 'a') FROM rooms WHERE temp IS DISTINCT FROM 20 "
    "AND (people > 2) IS NOT TRUE",
    "SELECT datediff('m', ts, now()), date_trunc('month', ts), hour(ts), to_str(ts, 'yyyy-MM-dd HH:mm') FROM rooms",
    "SELECT timestamp_floor('15m', ts), dateadd('h', -1, ts), to_str(ts, 'dd') FROM rooms",
    "SELECT r.ts, s.target FROM rooms r ASOF JOIN settings s ON (room) TOLERANCE 1h",
    "SELECT lag(temp, 2, 0.0) OVER (PARTITION BY room ORDER BY ts), lead(temp) OVER (ORDER BY ts) FROM rooms",
    "SELECT json_filter(doc -> 'steps', s => s.n > 1 and s.ok = false), json_set(doc, '$.a.b', 1) FROM alarms",
    "SELECT json_object('k', 1), json_array(1), split_part('a/b', '/', -1)",
    "INSERT INTO rooms REPLACE WHERE ts IN '2026-06-01' SELECT * FROM rooms WHERE ts IN '2026-06-01'",
    "ALTER TABLE rooms DROP PARTITION WHERE ts < '2026-05-01'",
    "SELECT DISTINCT room, coalesce(temp, 0.0), to_str(ts, 'dd')::LONG, CASE WHEN people > 2 THEN 1 END FROM rooms",
    "SELECT s.ts FROM settings s LEFT JOIN rooms r ON s.room = r.room WHERE r.room IS NULL "
    "UNION ALL SELECT ts FROM rooms",
    "SELECT ts, json_array_agg(room) FROM rooms WHERE room LIKE 'a%' OR room ILIKE 'H%' GROUP BY ts",
    "CREATE TABLE every_clause (ts TIMESTAMP, room SYMBOL) TIMESTAMP(ts) PARTITION BY DAY TTL 30 DAYS COMPRESSION ON "
    "DEDUP UPSERT KEYS(ts, room)",
    "SHOW TABLES",
    "SHOW COLUMNS FROM rooms",
    "SHOW CREATE TABLE rooms",
    "SHOW PARTITIONS FROM rooms",
    "EXPLAIN DELETE FROM rooms",
    "EXPLAIN CREATE MATERIALIZED VIEW rooms_hourly AS SELECT ts, room, max(temp) AS top FROM rooms SAMPLE BY 1h",
    "CREATE MATERIALIZED VIEW rooms_hourly REFRESH ON COMMIT AS "
    "SELECT ts, room, max(temp) AS top FROM rooms SAMPLE BY 1h",
    "ALTER MATERIALIZED VIEW rooms_hourly SET REFRESH ON READ",
    "ALTER MATERIALIZED VIEW rooms_hourly SET REFRESH ON CLOSE DELAY 5m",
    "ALTER MATERIALIZED VIEW rooms_hourly SET REFRESH EVERY 10m",
    "SELECT * FROM rooms_hourly",
    "SELECT * FROM materialized_views()",
    "DROP MATERIALIZED VIEW rooms_hourly",
    "CREATE MATERIALIZED VIEW rooms_ranked FULL REFRESH AS "
    "SELECT ts, room, row_number() OVER (PARTITION BY room ORDER BY ts) AS n FROM rooms",
    "DROP MATERIALIZED VIEW rooms_ranked",
)


def rows(server: Server, sql: str) -> list[str]:
    """The answer's rows as the page shows them; a refusal is one row that starts with `refused`."""
    try:
        answer = server.execute(sql)
    except urllib.error.HTTPError as error:
        with error:
            return [f"refused {error.code} {json.load(error)['error']}"]
    return [" | ".join(map(str, row)) for row in answer.get("dataset", [])]


def test_skill(server: Server) -> None:
    """Every example in the page's order, then the forms it names in words."""
    wrong = []
    shown = 0
    for block, expected in EXAMPLE.findall(SKILL):
        for statement in filter(str.strip, block.split(";\n")):
            answer = rows(server, statement)
            if answer and answer[0].startswith("refused"):
                wrong.append((statement, answer))
        if expected:
            shown += 1
            if answer != expected.splitlines():
                wrong.append((block, answer))
    for statement in TAKEN:
        answer = rows(server, statement)
        if answer and answer[0].startswith("refused"):
            wrong.append((statement, answer))
    for statement, said in REFUSED.items():
        answer = "".join(rows(server, statement))
        if not (answer.startswith("refused 400") and said in answer):
            wrong.append((statement, f"is not refused with {said!r}", answer))
    assert not wrong, "\n".join(map(str, wrong))
    # a block the pattern misses would go unchecked
    examples = EXAMPLE.findall(SKILL)
    assert len(examples) == len(re.findall(r"^\s*```\s*sql", SKILL, re.MULTILINE))
    assert shown == len(re.findall(r"^\s*```\s*text", SKILL, re.MULTILINE))


def test_the_table_is_covered() -> None:
    """Each form the page calls refused is in `REFUSED`; each function it names instead is in a statement that runs."""
    refused = " ".join(REFUSED).lower()
    run = " ".join((*TAKEN, *(block for block, _ in EXAMPLE.findall(SKILL)))).lower()
    table = SKILL.split("| Refused | Write |\n|---|---|\n")[1].split("\n\n")[0]
    for line in table.splitlines():
        form, instead = line.strip("| ").split(" | ")
        for code in CODE.findall(form):
            assert WORD.search(code)[0].lower() in refused, code
        for name in CALL.findall(" ".join(CODE.findall(instead))):
            assert name.lower() + "(" in run, name
