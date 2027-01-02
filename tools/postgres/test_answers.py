"""Tests of the tool that asks PostgreSQL, without a PostgreSQL: what psql writes is given to it.

Usage: python3 -I tools/postgres/test_answers.py.
"""

import contextlib
import io
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import answers
import statements

PLACE = re.compile(r"\{\w+\}")


def written(columns: list[tuple[str, str]], rows: list[list[str]], *states: str) -> str:
    """What psql writes for one statement: its columns, its rows, and the SQLSTATE of each of its parts."""
    def table(lines: list[list[str]]) -> str:
        return answers.ROW_END.join(answers.VALUE_END.join(line) for line in lines) + "\n" if lines else ""
    *before, last = states or ("00000",)
    return ("@@@\n" + "".join(f"@@@S {state}\n" for state in before)
            + f"@@@C\n{table([list(column) for column in columns])}@@@R\n{table(rows)}@@@S {last}\n")


class AnswersTest(unittest.TestCase):
    """From the statements to the file, and the file compared with another."""

    def test_ordered(self) -> None:
        """Only an ORDER BY outside every bracket orders the rows."""
        for statement, ordered in (("SELECT 1", False), ("SELECT k FROM t ORDER BY k", True),
                                   ("SELECT sum(k) OVER (ORDER BY k) FROM t", False),
                                   ("SELECT * FROM (SELECT k FROM t ORDER BY k) q", False),
                                   ("SELECT lag(k) OVER (ORDER BY k) FROM t ORDER BY 1", True)):
            with self.subTest(statement=statement):
                self.assertEqual(ordered, answers.is_ordered(statement))

    def test_values(self) -> None:
        """A value fits between the marks of the file, and a time has the form of ISO 8601."""
        for text, kind, value in (("~null~", "text", "\\N"), ("t", "boolean", "true"), ("f", "boolean", "false"),
                                  ("t", "text", "t"), ("a|b\t\\\n", "text", "a\\pb\\t\\\\\\n"),
                                  ("1.50", "number", "1.50"),
                                  ("2026-06-01 01:02:03.5", "timestamp", "2026-06-01T01:02:03.5"),
                                  ("2026-06-01", "timestamp", "2026-06-01T00:00:00"),
                                  ("2026-06-01 00:00:00+00", "timestamp", "2026-06-01T00:00:00"),
                                  ("infinity", "timestamp", "infinity")):
            with self.subTest(text=text, kind=kind):
                self.assertEqual(value, answers.value_of(text, kind))

    def test_kinds(self) -> None:
        """A type's length does not count, and a type cdb has none like keeps its name."""
        for name, kind in (("bigint", "whole"), ("numeric(10,2)", "number"), ("character varying(3)", "text"),
                           ("double precision", "floating"), ("timestamp without time zone", "timestamp"),
                           ("interval", "interval")):
            with self.subTest(name=name):
                self.assertEqual(kind, answers.kind_of(name))

    def test_script(self) -> None:
        """The setup runs first, and each part of a statement tells its SQLSTATE."""
        text = answers.script(["CREATE TABLE t (k {long})"], [("g", "DELETE FROM t; SELECT 1 -- one")])
        self.assertEqual(["CREATE TABLE t (k {long})", ";", "\\echo '@@@E' :ERROR", "\\echo '@@@'",
                          "DELETE FROM t", ";",
                          "\\echo '@@@S' :SQLSTATE", "\\echo '@@@C'", "SELECT 1 -- one", "\\gdesc", "\\echo '@@@R'",
                          "SELECT 1 -- one", ";", "\\echo '@@@S' :SQLSTATE"], text.splitlines())

    def test_lines(self) -> None:
        """Rows keep an order the statement gives, and are sorted where it gives none; an error is its SQLSTATE."""
        two = [["2", "~null~"], ["1", "a\nb"]]
        columns = [("k", "bigint"), ("s", "text")]
        asked = [("one", "SELECT k, s::{text} FROM t ORDER BY k"), ("one", "SELECT k, s FROM t"),
                 ("two", "DELETE FROM t; SELECT k FROM t"), ("two", "SELECT k FROM t WHERE false"), ("two", "SELECT x")]
        given = []

        def psql(script: str) -> str:
            given.append(script)
            return ("@@@E false\n" + written(columns, two) + written(columns, two)
                    + written(columns[:1], [], "42P01", "00000") + written(columns[:1], []) + written([], [], "42703"))
        self.assertEqual(
            ["setup\tCREATE TABLE t (k LONG,\\ns VARCHAR)",
             "one\tSELECT k, s::VARCHAR FROM t ORDER BY k\tordered\twhole|text\t2|\\N\t1|a\\nb",
             "one\tSELECT k, s FROM t\tany\twhole|text\t1|a\\nb\t2|\\N",
             "two\tDELETE FROM t; SELECT k FROM t\tany\terror\t42P01", "two\tSELECT k FROM t WHERE false\tany\twhole",
             "two\tSELECT x\tany\terror\t42703"],
            answers.ask(["CREATE TABLE t (k {long},\ns {text})"], asked, psql))
        self.assertIn("CREATE TABLE t (k bigint,\ns text)", given[0])
        self.assertIn("SELECT k, s::text FROM t", given[0])

    def test_unreadable(self) -> None:
        """A setup that failed and an answer too few stop the tool."""
        for output in ("@@@E true\n" + written([], []), "@@@E false\n", ""):
            with self.subTest(output=output), self.assertRaises(RuntimeError):
                answers.answers(output, [], [("g", "SELECT 1")])

    def test_same(self) -> None:
        """Numbers are the same to 12 digits; everything else to the letter."""
        line = "g\tSELECT 1\tany\tfloating|text\t"
        for one, other, same in (("0.1|a", "0.1|a", True), ("0.30000000000000004|a", "0.3|a", True),
                                 ("0.3000001|a", "0.3|a", False), ("\\N|a", "0|a", False), ("1|a", "1|b", False),
                                 ("1|a", "1|a\t1|a", False), ("1|1.0", "1|1", False)):
            with self.subTest(one=one, other=other):
                self.assertEqual(same, answers.same(line + one, line + other))
        self.assertFalse(answers.same("g\tS\tany\terror\t22003", "g\tS\tany\terror\t22012"))
        self.assertFalse(answers.same("g\tS\tany\twhole\t1", "g\tS\tany\tfloating\t1"))

    def test_differences(self) -> None:
        """A changed answer, a statement that is new and one that is gone are each told."""
        stored = ["setup\tCREATE", "g\ta\tany\twhole\t1", "g\tb\tany\twhole\t1", "g\tc\tany\twhole\t1"]
        fresh = ["setup\tCREATE", "g\ta\tany\twhole\t1", "g\tb\tany\twhole\t2", "g\td\tany\twhole\t1"]
        self.assertEqual(["no longer asked: g\tc\tany\twhole\t1",
                          "stored: g\tb\tany\twhole\t1\n   now: g\tb\tany\twhole\t2",
                          "not stored: g\td\tany\twhole\t1"], answers.differences(stored, fresh))


class StatementsTest(unittest.TestCase):
    """The fixed statements and the random ones."""

    def test_names(self) -> None:
        """Both databases have a name for everything a statement leaves open, and no statement is asked twice."""
        generator = statements.Generator(1)
        corpus = statements.corpus()
        asked = [text for _, text in [*corpus, *generator.statements(500)]]
        for names in (statements.CDB, statements.POSTGRES):
            left = [text for text in [*statements.setup(), *generator.setup(), *asked]
                    if PLACE.search(statements.named(text, names))]
            self.assertEqual([], left)
        self.assertEqual(len(corpus), len({text for _, text in corpus}))

    def test_stored(self) -> None:
        """The stored file holds these statements: whoever adds one makes the answers anew."""
        stored = [line.split("\t")[:2] for line in answers.STORED.read_text(encoding="utf-8").splitlines()]
        asked = [["setup", text] for text in statements.setup()] + [list(pair) for pair in statements.corpus()]
        self.assertEqual([[group, answers.escaped(statements.named(text, statements.CDB))] for group, text in asked],
                         stored)

    def test_seed(self) -> None:
        """A seed gives the same tables and statements again, another seed others; every shape has its turn."""
        one, twin, other = (statements.Generator(seed) for seed in (5, 5, 6))
        self.assertEqual((one.setup(), one.statements(90)), (twin.setup(), twin.statements(90)))
        self.assertNotEqual(statements.Generator(5).statements(90), other.statements(90))
        self.assertEqual(9, len({group for group, _ in other.statements(9)}))

    def test_forms(self) -> None:
        """The random statements hold the forms in which a NULL counts."""
        text = "\n".join(text for _, text in statements.Generator(5).statements(2_000))
        for form in ("= NULL", "<> NULL", "NULL <", "NOT IN (NULL", "NOT BETWEEN", "BETWEEN SYMMETRIC", "LIKE ''",
                     "LIKE NULL", "IS DISTINCT FROM", "IS NOT DISTINCT FROM", "NULLS FIRST", "NULLS LAST", "|| NULL",
                     "length(", "LEFT JOIN", "HAVING NOT", "NOT IN (SELECT", "CASE WHEN", "::{time}"):
            with self.subTest(form=form):
                self.assertIn(form, text)


class MainTest(unittest.TestCase):
    """The commands, and the container they run in."""

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.stored = Path(folder.name) / "made/answers.tsv"
        self.lines = ["setup\tCREATE", "g\ta\tany\twhole\t1"]
        for name, value in (("STORED", self.stored), ("ask", lambda *_: self.lines)):
            patch = mock.patch.object(answers, name, value)
            patch.start()
            self.addCleanup(patch.stop)

    def run_main(self, *words: str) -> tuple[int, str]:
        """The exit code and what was written to either output."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            return answers.main(list(words)), out.getvalue()

    def test_write_and_check(self) -> None:
        """What was written is the same when asked again; a changed answer fails the check and is shown."""
        self.assertEqual(0, self.run_main("write")[0])
        self.assertEqual("".join(line + "\n" for line in self.lines), self.stored.read_text(encoding="utf-8"))
        self.assertEqual([self.stored], list(self.stored.parent.iterdir()))
        self.assertEqual(0, self.run_main("check")[0])
        self.lines = ["setup\tCREATE", "g\ta\tany\twhole\t2"]
        code, text = self.run_main("check")
        self.assertEqual(1, code)
        self.assertIn("now: g\ta\tany\twhole\t2", text)

    def test_random(self) -> None:
        """The random answers go to the file named, with the seed shown."""
        out = self.stored.with_name("random.tsv")
        code, text = self.run_main("random", "--seed", "77", "--count", "9", "--out", str(out))
        self.assertEqual(0, code)
        self.assertIn("seed 77", text)
        self.assertEqual(self.lines, out.read_text(encoding="utf-8").splitlines())

    def test_not_asked(self) -> None:
        """A PostgreSQL that cannot be asked is exit 2, and the stored answers stay."""
        self.run_main("write")
        for error in (RuntimeError("no"), FileNotFoundError("docker"), subprocess.TimeoutExpired("docker", 1)):
            with self.subTest(error=error), mock.patch.object(answers, "ask", side_effect=error):
                self.assertEqual(2, self.run_main("write")[0])
        self.assertEqual(self.lines, self.stored.read_text(encoding="utf-8").splitlines())

    def container(self, *fails: str) -> list[tuple[str, ...]]:
        """The docker commands of one script, those of these names failing."""
        calls = []

        def docker(*words: str, given: str | None = None) -> subprocess.CompletedProcess[str]:
            calls.append(words)
            # the server is ready at the second question
            waits = "pg_isready" in words and sum("pg_isready" in call for call in calls) == 1
            failed = waits or any(name in words for name in fails)
            return subprocess.CompletedProcess(words, int(failed), stdout=f"answer to {given}", stderr="broken")
        with (mock.patch.object(answers, "docker", docker), mock.patch.object(answers, "POLL_SECONDS", 0),
              mock.patch.object(answers, "START_SECONDS", 0.05)):
            if fails:
                self.assertRaises(RuntimeError, answers.postgres, "SELECT 1")
            else:
                self.assertEqual("answer to SELECT 1", answers.postgres("SELECT 1"))
        return calls

    def test_container(self) -> None:
        """The container has no network, sorts by bytes, and is removed whatever fails."""
        calls = self.container()
        self.assertEqual(("run", "exec", "exec", "exec", "rm"), tuple(call[0] for call in calls))
        self.assertIn("postgres:18.6", calls[0])
        self.assertIn("POSTGRES_INITDB_ARGS=--locale=C --encoding=UTF8", calls[0])
        self.assertEqual("none", calls[0][calls[0].index("--network") + 1])
        name = calls[0][calls[0].index("--name") + 1]
        self.assertEqual(("rm", "--force", "--volumes", name), calls[-1])
        for failing in ("run", "pg_isready", "psql"):
            with self.subTest(failing=failing):
                self.assertEqual(("rm", "--force", "--volumes", name), self.container(failing)[-1])


if __name__ == "__main__":
    unittest.main()
