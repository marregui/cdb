"""Tests of the page's tables: cdb's place, missing numbers, and where the tables land in the page.

Usage: python3 -I tools/bench/test_page.py.
"""

import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock
from xml.etree import ElementTree

sys.path.insert(0, str(Path(__file__).resolve().parent))
import page
import workload


class PlaceTest(unittest.TestCase):
    """page.place."""

    def test_says_how_far_cdb_is_from_the_best_or_the_next(self) -> None:
        cases = (
            ("first, less is better", {"cdb": 1.0, "b": 3.3, "c": 9.0}, False, "1st, 3.3× ahead"),
            ("first, more is better", {"cdb": 300.0, "b": 100.0}, True, "1st, 3.0× ahead"),
            ("third", {"cdb": 20.0, "b": 10.0, "c": 5.0}, False, "3rd, 4.0× behind"),
            ("just ahead", {"cdb": 1.0, "b": 1.05}, False, "level with the best"),
            ("just behind", {"cdb": 1.05, "b": 1.0}, False, "level with the best"),
            ("alone", {"cdb": 1.0}, False, ""),
            ("not measured", {"a": 1.0, "b": 2.0}, False, ""),
        )
        for name, values, more, expected in cases:
            with self.subTest(name):
                self.assertEqual(page.place(values, more), expected)


class TableTest(unittest.TestCase):
    """page.number, page.table and page.fill."""

    def test_writes_numbers_without_an_exponent(self) -> None:
        shown = {0.0442: "0.044", 1.29: "1.3", 9.96: "10.0", 15.7: "16", 99.6: "100", 630_651.0: "630,651"}
        self.assertEqual({value: page.number(value) for value in shown}, shown)

    def test_marks_the_best_and_the_missing(self) -> None:
        rows = (page.Row("Load: s", "load"), page.Row("Never measured", "none"))
        printed = page.table("Loading", rows, {"load": {"cdb": 2.0, "SQLite": 120.4}}, ("cdb", "InfluxDB", "SQLite"))
        self.assertEqual(printed.splitlines()[2:], ["| Load: s | **2.0** | – | 120 | 1st, 60× ahead |"])

    def test_replaces_only_what_stands_in_the_table_s_place(self) -> None:
        text = "a\n<!-- numbers: load -->\nold\n<!-- end -->\nb\n"
        filled = page.fill(text, {"load": "new \\1"})
        self.assertEqual(filled, text.replace("old", "new \\1"))
        with self.assertRaises(KeyError):
            page.fill(text, {"questions": "x"})


class MainTest(unittest.TestCase):
    """page.main."""

    def test_writes_the_page_and_a_picture_with_a_dot_for_each_number(self) -> None:
        measures = [row.measure for row in (*page.WRITES, *page.LOAD, *page.RESOURCES)]
        results = {measure: {"cdb": [3.0, 1.0, 2.0], "SQLite": [4.0]} for measure in measures}
        results |= {f"query {query.name} ms": {"cdb": [2.0], "SQLite": [40.0]} for query in workload.QUERIES}
        with tempfile.TemporaryDirectory() as folder:
            raw, text, drawing = Path(folder, "raw.json"), Path(folder, "page.md"), Path(folder, "picture.svg")
            raw.write_text(json.dumps({"results": results}), encoding="utf-8")
            places = ("writes", "load", "questions", "resources")
            text.write_text("".join(f"<!-- numbers: {n} -->\n<!-- end -->\n" for n in places), encoding="utf-8")
            self.assertEqual(page.main([str(raw), str(text), str(drawing)]), 0)
            self.assertIn("| Readings: s | **2.0** | 4.0 | 1st, 2.0× ahead |", text.read_text("utf-8"))
            dots = ElementTree.parse(drawing).getroot().iter("{http://www.w3.org/2000/svg}circle")
            self.assertEqual(len(list(dots)), 2 + 2 * len(workload.QUERIES))
            text.write_text("no places\n", encoding="utf-8")
            with mock.patch("sys.stderr"):
                self.assertEqual(page.main([str(raw), str(text), str(drawing)]), 1)


if __name__ == "__main__":
    unittest.main()
