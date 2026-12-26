"""Writes the numbers of docs/benchmark.md and its picture from a file of raw measurements.

Usage: page.py RESULTS.json PAGE.md PICTURE.svg (see --help). In the page, everything between a line
`<!-- numbers: NAME -->` and the next `<!-- end -->` is replaced by the table NAME: writes, load, questions or
resources. The picture is written whole.

Exit codes: 0 done, 1 the page lacks a table's place, 2 a usage error.
"""

import argparse
import json
import math
import re
import statistics
import sys
from collections.abc import Mapping, Sequence
from pathlib import Path
from types import MappingProxyType
from typing import NamedTuple
from xml.sax.saxutils import escape

import workload

COLOURS = MappingProxyType({
    "cdb": "#E7C55A",
    "QuestDB": "#E06C75",
    "DuckDB": "#7FB7A3",
    "TimescaleDB": "#7AA2F7",
    "InfluxDB": "#C58AF9",
    "SQLite": "#E8E8E8",
})  # fmt: skip
PLACE_OF = re.compile(r"<!-- numbers: (\w+) -->\n.*?<!-- end -->", re.DOTALL)
# numbers within this ratio are called level: one round differs from the next by about as much
LEVEL = 1.1
MISSING = "–"
PLACES = ("1st", "2nd", "3rd", "4th", "5th", "6th")

Medians = Mapping[str, float]


class Row(NamedTuple):
    """One line of a table: what the reader sees, the measure's name in the results, and which way is better."""

    label: str
    measure: str
    more_is_better: bool = False


WRITES = (
    Row("One client, one row at a time: rows a second", "writes/s, 1 at once", more_is_better=True),
    Row("Eight clients, one row at a time each: rows a second", "writes/s, 8 at once", more_is_better=True),
    Row("Four clients, 1,000 rows at a time: rows a second", "stream rows/s", more_is_better=True),
    Row("One client, a typical write: ms", "write median ms, 1 at once"),
    Row("One client, the slowest write in 100: ms", "write p99 ms, 1 at once"),
)
LOAD = (
    Row("Readings: s", "load readings s"),
    Row("Events with a JSON document: s", "load events s"),
    Row("Calibrations, in small files: s", "load calibrations s"),
)
RESOURCES = (
    Row("From start to the first answer: s", "start to first answer s"),
    Row("Memory after the start: MB", "memory after start MB"),
    Row("Most memory while loading: MB", "memory while loading MB"),
    Row("Most memory while answering: MB", "memory while asking MB"),
    Row("Disk space of the three tables: MB", "disk MB"),
)


def number(value: float) -> str:
    """Two significant digits below 100, whole from there up."""
    if value >= 99.5:
        return f"{value:,.0f}"
    return f"{value:.1f}" if 1 <= value < 10 else f"{value:.2g}"


def times(one: float, other: float) -> float:
    """How many times the larger of two positive numbers holds the smaller."""
    return max(one, other) / min(one, other)


def place(values: Medians, more_is_better: bool) -> str:
    """cdb's place among `values`, and how many times it is ahead of the next or behind the first."""
    if "cdb" not in values or len(values) == 1:
        return ""
    ranked = sorted(values.values(), reverse=more_is_better)
    mine = values["cdb"]
    rank = ranked.index(mine)
    gap = times(mine, ranked[0] if rank else ranked[1])
    if gap < LEVEL:
        return "level with the best"
    return f"{PLACES[rank]}, {number(gap)}× {'behind' if rank else 'ahead'}"


def table(title: str, rows: Sequence[Row], results: Mapping[str, Medians], engines: Sequence[str]) -> str:
    """One Markdown table: a line for each row, the best number in bold, cdb's place in the last column.

    A measure without results has no line.
    """
    lines = [f"| {title} | {' | '.join(engines)} | cdb's place |", f"|---|{'--:|' * len(engines)}---|"]
    for row in rows:
        values = results.get(row.measure)
        if not values:
            continue
        best = max(values.values()) if row.more_is_better else min(values.values())
        shown = {name: f"**{number(value)}**" if value == best else number(value) for name, value in values.items()}
        cells = " | ".join(shown.get(name, MISSING) for name in engines)
        lines.append(f"| {row.label} | {cells} | {place(values, row.more_is_better)} |")
    return "\n".join(lines)


def picture(results: Mapping[str, Medians], engines: Sequence[str]) -> str:
    """One line for each question and one dot for each database, on a logarithmic scale of milliseconds."""
    rows = [(query.asks, results[f"query {query.name} ms"]) for query in workload.QUERIES]
    values = [value for _, by_engine in rows for value in by_engine.values()]
    low, high = math.floor(math.log10(min(values))), math.ceil(math.log10(max(values)))
    left, right, top, step = 470, 1060, 150, 30
    bottom = top + step * len(rows)

    def across(value: float) -> float:
        return left + (math.log10(value) - low) * (right - left) / (high - low)

    bright, dim = 'fill="#E8E8E8" font-size="14"', 'fill="#9AA0A6" font-size="13"'
    out = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1100 {bottom + 70}" '
        'font-family="-apple-system, Segoe UI, Helvetica, Arial, sans-serif">',
        f"<title>Time of {len(rows)} questions in {escape(', '.join(engines))}</title>",
        f'<rect width="1100" height="{bottom + 70}" fill="#161616"/>',
        '<text x="40" y="44" fill="#E7C55A" font-size="15" letter-spacing="3">HOW LONG EACH QUESTION TAKES</text>',
        '<text x="40" y="74" fill="#E8E8E8" font-size="21" font-weight="300">'
        "Further left is faster. Each vertical line is ten times slower than the one before.</text>",
    ]
    for spot, name in enumerate(engines):
        x = 46 + spot * 150
        out.append(f'<circle cx="{x}" cy="107" r="6" fill="{COLOURS[name]}"/>')
        out.append(f'<text x="{x + 12}" y="112" {bright}>{name}</text>')
    for power in range(low, high + 1):
        x = f"{across(10.0**power):.1f}"
        out.append(f'<line x1="{x}" y1="{top - 14}" x2="{x}" y2="{bottom}" stroke="#333333"/>')
        out.append(f'<text x="{x}" y="{bottom + 22}" {dim} text-anchor="middle">{10.0**power:,g} ms</text>')
    for line, (asks, by_engine) in enumerate(rows):
        y = top + step * line
        first, last = across(min(by_engine.values())), across(max(by_engine.values()))
        out.append(f'<text x="{left - 16}" y="{y + 5}" {bright} text-anchor="end">{escape(asks)}</text>')
        out.append(f'<line x1="{first:.1f}" y1="{y}" x2="{last:.1f}" y2="{y}" stroke="#555555"/>')
        # cdb comes last, so that no other dot covers it
        for name in reversed(engines):
            if name in by_engine:
                out.append(f'<circle cx="{across(by_engine[name]):.1f}" cy="{y}" r="6" fill="{COLOURS[name]}"/>')
    out.append(f'<text x="40" y="{bottom + 52}" {dim}>cdb · docs/benchmark</text>')
    return "\n".join([*out, "</svg>\n"])


def fill(page: str, tables: Mapping[str, str]) -> str:
    """The page with each table in its place; raise KeyError when a place is missing."""
    for name in tables:
        if name not in PLACE_OF.findall(page):
            raise KeyError(name)
    return PLACE_OF.sub(lambda place: f"<!-- numbers: {place[1]} -->\n{tables[place[1]]}\n<!-- end -->", page)


def main(argv: Sequence[str] | None = None) -> int:
    """Fill the page and draw the picture; see the module's text."""
    parser = argparse.ArgumentParser(description="Write the benchmark page's tables and picture from raw results.")
    parser.add_argument("results", type=Path, help="raw measurements, as bench.py writes them")
    parser.add_argument("page", type=Path, help="the Markdown page, changed in place")
    parser.add_argument("picture", type=Path, help="the SVG file to write")
    options = parser.parse_args(argv)
    raw = json.loads(options.results.read_text(encoding="utf-8"))["results"]
    results = {measure: {n: statistics.median(v) for n, v in by.items()} for measure, by in raw.items()}
    present = {name for by in results.values() for name in by}
    engines = [name for name in COLOURS if name in present]
    questions = [Row(query.asks, f"query {query.name} ms") for query in workload.QUERIES]
    tables = {
        "writes": table("Writing", WRITES, results, engines),
        "load": table("Loading files", LOAD, results, engines),
        "questions": table("Question, in ms", questions, results, engines),
        "resources": table("Resource", RESOURCES, results, engines),
    }
    try:
        filled = fill(options.page.read_text(encoding="utf-8"), tables)
    except KeyError as missing:
        print(f"{options.page} has no place for the table {missing}", file=sys.stderr)
        return 1
    options.page.write_text(filled, encoding="utf-8")
    options.picture.write_text(picture(results, engines), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
