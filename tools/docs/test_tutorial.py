"""Tests of the tutorial check: how it reads pages and compares answers, and a run against a stub in cdb's place.

Usage: python3 -I tools/docs/test_tutorial.py.
"""

import contextlib
import io
import os
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import tutorial
from tutorial import Answer, Example

README = """# x

## See it work

```sql
CREATE TABLE seen (n LONG);
SELECT n FROM seen;
```

```text
n
1
```

## Quick start

```sh
curl -fLO https://example.org/cdb-9.jar
shasum -a 256 -c SHA256SUMS
java --enable-native-access=ALL-UNNAMED -cp cdb-9.jar dev.marregui.cdb.CdbServe \\
  cdb-data/db 9100 --pg-port 8813 --auth-dir cdb-data/auth
```

```sh
echo "$SECRET $(echo 9100)"
```

It prints this, on one line:

```text
owner PORT
```

### With Homebrew
"""
SQL_PAGE = """# SQL

```sql
CREATE TABLE weather (
    ts TIMESTAMP
);
```

```sql
SELECT ts FROM weather;
```

```text
ts
2026-06-01T06:00:00Z
```

```sql
CREATE TABLE weather (ts TIMESTAMP);
```

### 13.4 Files

To run the examples, stop cdb, make the folder with `mkdir -p files/old`, and start cdb with the command you used
before and `--files-dir files` at its end.

```sql
ALTER TABLE weather DETACH PARTITION LIST '2026-06-01' TO PARQUET;
```

Copy its file:

```sh
cp cdb-data/db/weather/2026-06-01.*/data.parquet files/old/first.parquet
```

The day is gone. This reads it:

```sql
SELECT n FROM read_parquet('old/first.parquet');
```

It prints:

```text
n
1
```

A wrong line is named:

```sh
printf 'n\\nmany\\n' > files/n.csv
```

```sql
SELECT n FROM read_csv('n.csv', 'n LONG');
```

```text
cannot convert [value=many]
```

## 14. Reference
"""
# stands for `java`: answers every SELECT with the rows of its column, and refuses a table made twice
JAVA = '''#!{python} -I
import http.server, json, pathlib, sys, urllib.parse
files = sys.argv[sys.argv.index("--files-dir") + 1] if "--files-dir" in sys.argv else "none"
made = set()
class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)["query"][0]
        words = query.split()
        code, reply = 200, {{"ddl": "OK"}}
        if words[0] == "ALTER":
            day = pathlib.Path("cdb-data/db", words[2], words[6].strip("'") + ".7")
            day.mkdir(parents=True)
            (day / "data.parquet").touch()
        elif "read_parquet" in query and not pathlib.Path(files, query.split("'")[1]).exists():
            code, reply = 400, {{"error": "no such file"}}
        elif "read_csv" in query and "many" in pathlib.Path(files, query.split("'")[1]).read_text():
            code, reply = 400, {{"error": "cannot convert [value=many]"}}
        elif words[0] == "SELECT":
            value = 1 if words[1] == "n" else "2026-06-01T06:00:00.000000Z"
            reply = {{"columns": [{{"name": words[1]}}], "dataset": [[value]]}}
        elif words[2] in made:
            code, reply = 400, {{"error": "cannot create existing table [table=" + words[2] + "]"}}
        made.add(words[2])
        self.send_response(code)
        self.end_headers()
        self.wfile.write(json.dumps(reply).encode())
    def log_message(self, *arguments):
        pass
server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
pathlib.Path("cdb-data/auth").mkdir(parents=True, exist_ok=True)
pathlib.Path("cdb-data/auth/secret").write_text("owner")
print(f"cdb serving [root=db, address=127.0.0.1, port={{server.server_port}}, pgPort=7, auth=true]", flush=True)
server.serve_forever()
'''


class PagesTest(unittest.TestCase):
    """How examples are read from a page and compared with an answer."""

    def test_joins_an_answer_to_the_example_before_it(self) -> None:
        page = ("# p\n```sql\nA;\n```\n\n```text\na\n```\n\n```sql\nB;\n```\nIt prints:\n```\nb\n```\n"
                "```sql\nC;\n```\n# end\n")
        found = tutorial.examples("p.md", page, "# ", "# end")
        self.assertEqual([Example("p.md", 2, "sql", "A;\n", "a\n"), Example("p.md", 10, "sql", "B;\n", "b\n"),
                          Example("p.md", 17, "sql", "C;\n", None)], found)
        self.assertEqual([], list(tutorial.unclaimed(found)))

    def test_names_an_answer_without_an_example(self) -> None:
        for name, page, line in (
            ("the first block", "# p\n```text\na\nb\n```\n# end\n", 2),
            ("after another answer", "# p\n```sql\nA;\n```\n```text\na\n```\nor\n```json\na\n```\n# end\n", 9),
        ):
            with self.subTest(name):
                self.assertEqual([f"p.md:{line}: no example claims this result: a"],
                                 list(tutorial.unclaimed(tutorial.examples("p.md", page, "# ", "# end"))))

    def test_refuses_a_page_without_the_part(self) -> None:
        with self.assertRaisesRegex(ValueError, "p.md has no part from '# a' to '# b'"):
            tutorial.examples("p.md", "# a\n", "# a", "# b")

    def test_compares_columns_rows_and_plans(self) -> None:
        row = (("2026-06-01T06:00:00Z", "sensor fault", "NULL"),)
        columns = ("ts", "note", "temp")
        page = "ts                    note          temp\n2026-06-01T06:00:00Z  sensor fault  NULL\n"
        cases = {
            "the same": ("SELECT 1", page, Answer(columns, row), None),
            "another column": ("SELECT 1", page, Answer(("ts", "note", "t"), row), "the page prints the columns"),
            "another value": ("SELECT 1", page, Answer(columns, ((*row[0][:2], "1.0"),)), "sensor fault  1.0"),
            "a row less": ("SELECT 1", page, Answer(columns), "no rows"),
            "the same plan": ("EXPLAIN SELECT 1", "Scan  a\n  b\n", Answer(("plan",), (("Scan  a",), ("  b",))), None),
            "the start of a plan": ("EXPLAIN SELECT 1", "Scan a\n", Answer(("plan",), (("Scan a",), ("  b",))), None),
            "a plan shorter than printed": ("EXPLAIN SELECT 1", "Scan a\n  b\n", Answer(("plan",), (("Scan a",),)),
                                            "  b"),
            "another plan": ("EXPLAIN SELECT 1", "Scan a\n", Answer(("plan",), (("Scan b",),)), "Scan b"),
        }
        for name, (sql, text, answer, fault) in cases.items():
            with self.subTest(name):
                found = tutorial.compare(Example("p.md", 1, "sql", sql, text), answer)
                if fault is None:
                    self.assertIsNone(found)
                else:
                    self.assertIn(fault, found)

    def test_prints_values_as_the_pages_do(self) -> None:
        values = {None: "NULL", True: "true", "1.50": "1.50", 7: "7", "2026-06-01T06:00:00.120000Z":
                  "2026-06-01T06:00:00.12Z", "2026-06-01T06:00:00.000000Z": "2026-06-01T06:00:00Z"}
        for value, text in values.items():
            with self.subTest(text):
                self.assertEqual(text, tutorial.cell(value))
        self.assertEqual("[0.5,null]", tutorial.cell(["0.5", None]))


class RunTest(unittest.TestCase):
    """tutorial.main on two small pages, with a stub in Java's place."""

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        (self.root / "docs").mkdir()
        (self.root / "cdb.jar").touch()
        java = self.root / "java"
        java.write_text(JAVA.format(python=sys.executable), encoding="utf-8")
        java.chmod(java.stat().st_mode | stat.S_IXUSR)

    def check(self, readme: str, sql_page: str) -> tuple[int, str, str]:
        """The exit code, the output and the errors of a run on the two pages."""
        (self.root / "README.md").write_text(readme, encoding="utf-8")
        (self.root / "docs/cdb-sql.md").write_text(sql_page, encoding="utf-8")
        path = f"{self.root}{os.pathsep}{os.environ['PATH']}"
        with (mock.patch.dict(os.environ, {"PATH": path}), contextlib.redirect_stdout(io.StringIO()) as out,
              contextlib.redirect_stderr(io.StringIO()) as errors):
            code = tutorial.main([str(self.root / "cdb.jar"), "--checkout", str(self.root)])
        return code, out.getvalue(), errors.getvalue()

    def test_passes_pages_that_run_as_written(self) -> None:
        readme = README.replace('$(echo 9100)"', 'PORT"')
        self.assertEqual((0, "", "11 examples, 0 do not run as written\n"), self.check(readme, SQL_PAGE))

    def test_gives_shell_blocks_the_port_of_the_server(self) -> None:
        code, out, _ = self.check(README, SQL_PAGE)
        self.assertEqual(1, code)
        self.assertRegex(out, r"^README\.md:24: the page prints\n    owner PORT\n  cdb answers\n    owner \d+\n$")

    def test_names_a_table_two_pages_make(self) -> None:
        readme = README.replace('$(echo 9100)"', 'PORT"').replace("seen", "weather")
        code, out, _ = self.check(readme, SQL_PAGE)
        self.assertEqual((1, "docs/cdb-sql.md:3: CREATE TABLE weather (ts TIMESTAMP)\n"
                             "  is refused: cannot create existing table [table=weather]\n"), (code, out))

    def test_compares_a_result_behind_a_sentence_and_the_examples_on_files(self) -> None:
        readme = README.replace('$(echo 9100)"', 'PORT"')
        behind = SQL_PAGE.replace("```\n\n```text\nts\n2026-06-01T06",
                                  "```\n\nIt prints:\n\n```text\nts\n2027-06-01T06")
        for name, page, fault in (
            ("behind a sentence", behind, "docs/cdb-sql.md:9: the page prints\n    2027-06-01T06:00:00Z\n"),
            ("the archived day", SQL_PAGE.replace("n\n1\n", "n\n2\n"), "docs/cdb-sql.md:39: the page prints\n    2\n"),
            ("a copy to another name", SQL_PAGE.replace("files/old/first", "files/old/second"),
             "docs/cdb-sql.md:39: SELECT n FROM read_parquet('old/first.parquet')\n  is refused: no such file"),
            ("a copy from another place", SQL_PAGE.replace("db/weather/2026-06-01.", "db/weather/2026-06-02."),
             "docs/cdb-sql.md:33: exit 1: cp: "),
            ("a folder it cannot make", SQL_PAGE.replace("mkdir -p files/old", "mkdir files/old"),
             "docs/cdb-sql.md: mkdir files/old: exit 1: mkdir: "),
            ("another error", SQL_PAGE.replace("[value=many]", "[value=few]"),
             "  is refused: cannot convert [value=many]"),
            ("an error that does not come", SQL_PAGE.replace("nmany", "n7"), "the page prints the columns"),
            ("a result without an example", SQL_PAGE.replace("## 14. ", "```text\nmore\n```\n\n## 14. "),
             "no example claims this result: more"),
            ("SQL in a shell block", SQL_PAGE.replace("```sql\nSELECT ts", "```sh\necho ts"),
             "docs/cdb-sql.md:9: "),
        ):
            with self.subTest(name):
                code, out, _ = self.check(readme, page)
                self.assertEqual(1, code)
                self.assertIn(fault, out)
        code, _, errors = self.check(readme, SQL_PAGE.replace("stop cdb", "end cdb"))
        self.assertEqual((2, "docs/cdb-sql.md does not say how to start cdb with a files folder\n"),
                         (code, errors))

    def test_says_when_it_cannot_run(self) -> None:
        cases = {
            "a step before the start it does not know": README.replace("shasum -a", "sudo -a"),
            "no quick start": README.replace("## Quick start", "## Start"),
        }
        for name, readme in cases.items():
            with self.subTest(name):
                code, out, errors = self.check(readme, SQL_PAGE)
                self.assertEqual((2, ""), (code, out))
                self.assertIn("README.md", errors)
        (self.root / "java").write_text("#!/bin/sh\necho no memory\n", encoding="utf-8")
        code, _, errors = self.check(README, SQL_PAGE)
        self.assertEqual((2, "cdb did not start:\nno memory\n\n"), (code, errors))

    def test_tells_what_it_found_and_what_cdb_said_when_cdb_ends_in_the_middle(self) -> None:
        stub = self.root / "java"
        ends = stub.read_text(encoding="utf-8").replace(
            "        made.add(words[2])\n",
            "        if 'ts' in words:\n            print('out of memory', flush=True)\n            os._exit(1)\n"
            "        made.add(words[2])\n").replace("import http.server, ", "import os, http.server, ")
        stub.write_text(ends, encoding="utf-8")
        code, out, errors = self.check(README, SQL_PAGE)
        self.assertEqual(2, code)
        self.assertIn("README.md:24: the page prints\n    owner PORT\n", out)
        self.assertIn("\ncdb said:\ncdb serving [", errors)
        self.assertIn("out of memory", errors)

    def test_counts_no_psql_example_it_cannot_run(self) -> None:
        readme = README.replace('echo "$SECRET $(echo 9100)"', "psql -p 8813")
        readme = readme.replace("It prints this, on one line:\n\n```text\nowner PORT\n```\n", "")
        told = "README.md:24: not run, there is no psql here\n"
        for ci, expected in (("", (0, "", told + "10 examples, 0 do not run as written\n")),
                             ("true", (1, told, "10 examples, 1 do not run as written\n"))):
            with (self.subTest(ci), mock.patch.dict(os.environ, {"CI": ci}),
                  mock.patch.object(tutorial.shutil, "which", return_value=None)):
                self.assertEqual(expected, self.check(readme, SQL_PAGE))

    def test_leaves_nothing_when_it_is_terminated(self) -> None:
        (self.root / "README.md").write_text(README, encoding="utf-8")
        (self.root / "docs/cdb-sql.md").write_text(SQL_PAGE, encoding="utf-8")
        # stands for a cdb that never says it serves
        started = self.root / "started"
        (self.root / "java").write_text(f"#!/bin/sh\necho $$ > {started}.new\nmv {started}.new {started}\n"
                                        "exec sleep 300\n", encoding="utf-8")
        temporary = self.root / "temporary"
        temporary.mkdir()
        environment = {**os.environ, "PATH": f"{self.root}{os.pathsep}{os.environ['PATH']}", "TMPDIR": str(temporary)}
        run = subprocess.Popen([sys.executable, "-I", tutorial.__file__, str(self.root / "cdb.jar"), "--checkout",
                                str(self.root)], env=environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 30.0
            while not started.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            server = int(started.read_text(encoding="utf-8"))
            run.terminate()
            self.assertEqual(143, run.wait(30.0))
        finally:
            run.kill()
            run.wait(30.0)
        self.assertRaises(ProcessLookupError, os.kill, server, 0)
        self.assertEqual([], list(temporary.iterdir()))


if __name__ == "__main__":
    unittest.main()
