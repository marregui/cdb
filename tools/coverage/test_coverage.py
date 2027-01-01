"""Tests of the coverage check: a small module, its report, and the two files of config/coverage."""

import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import coverage  # noqa: E402

SOURCE = """\
package dev.marregui.cdb.text;
final class Words {
    int first() {
        return 1;
    }
    int second(final boolean yes) {
        return yes ? 2 : 3;
    }
    int third() {
        return 4;
    }
}
"""


def line(number: int, missed: bool, branches: int = 0) -> str:
    """A line of the report: run or not, with so many branches missed."""
    return f'<line nr="{number}" mi="{int(missed)}" ci="{int(not missed)}" mb="{branches}" cb="0"/>'


class CoverageTest(unittest.TestCase):
    """coverage.py, run on a checkout of one class."""

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.checkout = Path(folder.name)
        self.source = self.checkout / "engine/src/main/java/dev/marregui/cdb/text/Words.java"
        self.source.parent.mkdir(parents=True)
        self.source.write_text(SOURCE, encoding="utf-8")
        (self.source.parent / "Other.java").write_text("return;\n", encoding="utf-8")
        (self.checkout / "config/coverage").mkdir(parents=True)
        self.exceptions = self.checkout / coverage.EXCEPTIONS
        self.exceptions.write_text("# nothing\n", encoding="utf-8")
        self.packages = self.checkout / coverage.PACKAGES
        self.packages.write_text("# nothing\n", encoding="utf-8")

    def run_check(self, *lines: str, write: bool = False, others: str = "") -> tuple[int, str]:
        """The exit code and the output for a report with these lines, and with the packages of `others`."""
        report = self.checkout / "report.xml"
        report.write_text('<report name="cdb"><package name="dev/marregui/cdb/text"><sourcefile name="Words.java">'
                          f'{"".join(lines)}</sourcefile></package>{others}</report>', encoding="utf-8")
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = coverage.main([str(report), "--checkout", str(self.checkout), *(["--write"] if write else [])])
        return code, out.getvalue()

    def test_passes_the_numbers_it_wrote(self) -> None:
        lines = (line(4, True), line(7, False, 1), line(10, False))
        self.assertEqual((0, ""), self.run_check(*lines, write=True))
        self.assertIn("\ntext 1 1\n  Words.java ", self.packages.read_text(encoding="utf-8"))
        self.assertEqual((0, "1 packages miss 1 lines and 1 branches, 0 faults\n"), self.run_check(*lines))

    def test_names_the_new_missed_line(self) -> None:
        self.run_check(line(4, True), line(7, False), line(10, False), write=True)
        # two lines come in above, so the line missed before has another number
        moved = SOURCE.replace("    int first", "    // one\n    // two\n    int first")
        self.source.write_text(moved, encoding="utf-8")
        for name, lines, new in (
            ("a line", (line(6, True), line(9, False), line(12, True)), "  Words.java: 12\n"),
            ("a branch", (line(6, True), line(9, False, 1), line(12, False)), "  Words.java: 9 (branches: 1)\n"),
        ):
            with self.subTest(name):
                code, out = self.run_check(*lines)
                self.assertEqual(1, code)
                self.assertIn("text misses ", out)
                self.assertIn(new, out)

    def test_counts_each_new_line_of_the_same_text_alone(self) -> None:
        self.run_check(line(4, False), write=True)
        # two lines alike after lines alike have one mark
        self.source.write_text("int a(boolean y) {\nreturn y ? 1 : 2;\n}\n" * 2, encoding="utf-8")
        code, out = self.run_check(line(2, False, 1), line(5, False, 1))
        self.assertEqual(1, code)
        self.assertIn("2 (branches: 1)", out)
        self.assertIn("5 (branches: 1)", out)

    def test_refuses_a_file_that_is_not_utf_8(self) -> None:
        for path in (self.packages, self.source):
            with self.subTest(path.name):
                before = path.read_bytes()
                path.write_bytes(b"caf\xe9\n")
                code, out = self.run_check(line(4, True))
                self.assertEqual(2, code)
                self.assertIn(f"cannot read {path}", out)
                path.write_bytes(before)

    def test_asks_for_a_lower_number(self) -> None:
        self.run_check(line(4, True), line(7, False, 2), write=True)
        code, out = self.run_check(line(4, False), line(7, False))
        self.assertEqual(0, code)
        self.assertIn("text misses 0 lines and 0 branches, fewer than the 1 lines and 2 branches", out)

    def test_lets_a_package_whose_threads_race_differ(self) -> None:
        self.packages.write_text("text 1 0 +1 +1 two runs differed\n", encoding="utf-8")
        used = "passed by its allowance of 1 lines and 1 branches (two runs differed)"
        for name, lines, code, is_used in (
            ("as far as the allowance", (line(4, True), line(7, False, 1), line(10, True)), 0, True),
            ("more lines", (line(3, True), line(4, True), line(10, True)), 1, False),
            ("more branches", (line(7, False, 2),), 1, False),
            ("as many as known", (line(4, True),), 0, False),
            ("fewer, not asked to be lowered", (line(4, False),), 0, False),
        ):
            with self.subTest(name):
                found, out = self.run_check(*lines)
                self.assertEqual(code, found)
                self.assertEqual(is_used, used in out, out)
                self.assertNotIn("lower them", out)
        self.run_check(line(4, False), write=True)
        self.assertIn("\ntext 0 0 +1 +1 two runs differed\n", self.packages.read_text(encoding="utf-8"))

    def test_refuses_an_allowance_without_its_numbers_and_reason(self) -> None:
        for text in ("text 1 0 +1", "text 1 0 +1 +1", "text 1 0 +1 why not", "text 1 0 1 1 two runs differed"):
            with self.subTest(text):
                self.packages.write_text(text + "\n", encoding="utf-8")
                code, out = self.run_check(line(4, True))
                self.assertEqual(2, code)
                self.assertIn("packages.txt:1: expected a class, or ", out)

    def test_refuses_a_package_named_twice_and_a_class_without_one(self) -> None:
        for name, text, told in (
            ("twice", "text 0 0\ntext 9 9\n", "packages.txt:2: the package text is there twice"),
            ("no package", "  Words.java 1a2b\ntext 1 0\n",
             "packages.txt:1: the class Words.java comes before any package"),
        ):
            with self.subTest(name):
                self.packages.write_text(text, encoding="utf-8")
                self.assertEqual((2, told), (lambda code, out: (code, out.strip()))(*self.run_check(line(4, True))))

    def test_refuses_the_report_of_another_checkout(self) -> None:
        code, out = self.run_check(line(99, True))
        self.assertEqual(2, code)
        self.assertIn("names line 99 of dev/marregui/cdb/text/Words.java, which has 12", out)

    def test_names_a_package_that_only_one_of_the_two_has(self) -> None:
        self.run_check(line(4, False), write=True)
        covered = '<package name="dev/marregui/cdb/json"/>'
        code, out = self.run_check(line(4, False), others=covered)
        self.assertEqual(1, code)
        self.assertIn("json is in the report, and config/coverage/packages.txt does not have it", out)
        self.assertEqual((0, ""), self.run_check(line(4, False), others=covered, write=True))
        self.assertEqual(0, self.run_check(line(4, False), others=covered)[0])
        code, out = self.run_check(line(4, False))
        self.assertEqual(1, code)
        self.assertIn("json is in config/coverage/packages.txt, and the report does not have it", out)

    def test_leaves_out_the_exceptions(self) -> None:
        self.run_check(line(4, False), write=True)
        for name, left_out, code in (
            ("as many as it misses", "text/Words.java 1 1 no caller can", 0),
            ("fewer", "text/Words.java 1 0 no caller can", 1),
            ("more", "text/Words.java 2 1 no caller can", 0),
            ("without a reason", "text/Words.java 1 1", 2),
        ):
            with self.subTest(name):
                self.exceptions.write_text(left_out + "\n", encoding="utf-8")
                self.assertEqual(code, self.run_check(line(4, True), line(7, False, 1))[0])

    def test_takes_off_no_more_than_a_class_misses(self) -> None:
        self.run_check(line(4, False), write=True)
        self.exceptions.write_text("text/Words.java 1 1 no caller can\n", encoding="utf-8")
        told = "exceptions.txt leaves out 1 lines and 1 branches of text/Words.java, which misses "
        code, out = self.run_check(line(4, False))
        self.assertEqual(0, code)
        self.assertIn(told + "0 lines and 0 branches: lower it", out)
        # the line the exception does not need makes no room for the class beside it
        code, out = self.run_check(
            line(4, False), "</sourcefile>", '<sourcefile name="Other.java">', line(1, True))
        self.assertEqual(1, code)
        self.assertIn("text misses 1 lines and 0 branches", out)
        self.assertIn("  Other.java: 1", out)

    def test_refuses_a_report_it_cannot_compare(self) -> None:
        report = self.checkout / "report.xml"
        for name, text in (("no package", '<report name="cdb"/>'), ("not XML", "x")):
            with self.subTest(name):
                report.write_text(text, encoding="utf-8")
                with contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(2, coverage.main([str(report), "--checkout", str(self.checkout)]))


if __name__ == "__main__":
    unittest.main()
