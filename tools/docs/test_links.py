"""Tests of the link check on a small repository.

Usage: python3 -I tools/docs/test_links.py.
"""

import contextlib
import io
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import links

GUIDE = """# The guide

## 1. Start, stop & `--bind`
## Same
## Same

[up](../README.md#top) [here](#1-start-stop----bind) [again](#same-1)
"""


class LinksTest(unittest.TestCase):
    """links.main on a repository of two pages and a picture."""

    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        subprocess.run(["git", "init", "-q", folder.name], check=True, timeout=60)
        (self.root / "docs").mkdir()
        (self.root / "docs/guide.md").write_text(GUIDE, encoding="utf-8")
        (self.root / "docs/a.svg").write_text("<svg/>", encoding="utf-8")
        (self.root / ".gitignore").write_text("built.md\n", encoding="utf-8")
        (self.root / "built.md").write_text("# Built\n", encoding="utf-8")

    def check(self, text: str) -> tuple[int, str]:
        """The exit code and the output for a README of `text`."""
        (self.root / "README.md").write_text(f"# Top\n{text}\n", encoding="utf-8")
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()):
            return links.main([str(self.root)]), out.getvalue()

    def test_accepts_what_exists(self) -> None:
        cases = {
            "a page": "[g](docs/guide.md)",
            "a folder": "[d](docs) [d](docs/)",
            "a heading with punctuation and code": "[g](docs/guide.md#1-start-stop----bind)",
            "a heading that repeats": "[g](docs/guide.md#same) [g](docs/guide.md#same-1)",
            "a picture inside a link": "[![a](docs/a.svg)](docs/guide.md)",
            "a title": '[g](docs/guide.md "The guide")',
            "a link over two lines": "[the\nguide](docs/guide.md)",
            "another title": "[g](docs/guide.md 'The guide') [g](docs/guide.md (The guide))",
            "a reference": '[g][The  guide] [the guide][]\n\n[the guide]: docs/guide.md#same "The guide"',
            "a reference in a quote": "> [g][1]\n>\n> [1]: <docs/guide.md>",
            "a picture with a reference": "[![a](docs/a.svg)][1] ![a][2]\n\n[1]: docs\n[2]: docs/a.svg",
            "a label alone is text": "[none] and a[0]",
            "HTML": '<a href="docs/guide.md#same"><img\n  alt="a > b" src=\'docs/a.svg\'></a> <img src=docs/a.svg>',
            "HTML of the web": '<a href="https://example.org/none?a=1&amp;b=2">w</a>',
            "HTML in code": "`<img src=\"none.svg\">`\n\n```html\n<img src=\"none.svg\">\n```",
            "a reference in code": "`a[0][1]`\n\n```text\na[0][1]\n[g]: none.md\n```",
            "the web": "[w](https://example.org/none) [m](mailto:a@example.org)",
            "pictures for widths": '<source srcset="docs/a.svg 1x, docs/a.svg 2x">',
            "headings over a line": "A `title`\n=====\n\nAnother\n---\n\n[g](#a-title) [g](#another)",
            "code over two lines": "`a\n[g](none.md)`",
            "code": "`[g](none.md)`\n\n```text\n[g](none.md)\n# No heading\n```",
        }
        for name, text in cases.items():
            with self.subTest(name):
                self.assertEqual((0, ""), self.check(text))

    def test_names_the_page_the_line_and_the_link_that_leads_nowhere(self) -> None:
        cases = {
            "a page": ("[g](docs/none.md)", "docs/none.md: there is no docs/none.md"),
            "another case of a name": ("[g](docs/Guide.md)", "docs/Guide.md: there is no docs/Guide.md"),
            "a picture": ("![a](docs/b.svg)", "docs/b.svg: there is no docs/b.svg"),
            "a picture inside a link": ("[![a](docs/b.svg)](docs)", "docs/b.svg: there is no docs/b.svg"),
            "an anchor": ("[g](docs/guide.md#stop)", "docs/guide.md#stop: docs/guide.md has no heading for #stop"),
            "one repetition too many": ("[g](docs/guide.md#same-2)",
                                        "docs/guide.md#same-2: docs/guide.md has no heading for #same-2"),
            "an anchor of the page": ("[g](#none)", "#none: README.md has no heading for #none"),
            "a heading inside code": ("[g](#no)\n```sh\n# No\n```", "#no: README.md has no heading for #no"),
            "a file git ignores": ("[b](built.md)", "built.md: there is no built.md"),
            "a page with another title": ("[g](docs/none.md 'None')", "docs/none.md: there is no docs/none.md"),
            "a name with a space": ("[g](<docs/no ne.md>)", "docs/no ne.md: there is no docs/no ne.md"),
            "a definition": ("[1]: docs/none.md\n\n[g][1]", "docs/none.md: there is no docs/none.md"),
            "a definition's anchor": ('[1]: docs/guide.md#stop "Stop"\n\n[g][1]',
                                      "docs/guide.md#stop: docs/guide.md has no heading for #stop"),
            "a reference without definition": ("[g][none]", "[none]: the page does not define this label"),
            "a short reference without definition": ("[none][]", "[none]: the page does not define this label"),
            "a picture with such a reference": ("[![a](docs/a.svg)][none]",
                                                "[none]: the page does not define this label"),
            "an HTML picture": ('<img width="9" src="docs/b.svg">', "docs/b.svg: there is no docs/b.svg"),
            "an HTML picture in single quotes": ("<img src='docs/b.svg'>", "docs/b.svg: there is no docs/b.svg"),
            "an HTML picture without quotes": ("<IMG SRC=docs/b.svg>", "docs/b.svg: there is no docs/b.svg"),
            "an HTML link": ('<a href="#none">n</a>', "#none: README.md has no heading for #none"),
            "pictures for widths": ('<source srcset="docs/a.svg 1x, docs/b.svg 2x">',
                                    "docs/b.svg: there is no docs/b.svg"),
            "no target": ("[g]()", "(): the link names no target"),
            "a target to be": ("[g](#)", "(#): the link names no target"),
            "an HTML target to be": ('<a href="#">n</a>', "(#): the link names no target"),
            "an anchor of a folder": ("[g](docs#same)", "docs#same: docs is a folder, which has no headings"),
            "a path out of the checkout": ("[b](../x.md)", "../x.md: there is no ../x.md"),
        }
        for name, (text, fault) in cases.items():
            with self.subTest(name):
                self.assertEqual((1, f"README.md:2: {fault}\n"), self.check(text))

    def test_counts_the_lines_of_code_before_a_link(self) -> None:
        self.assertEqual((1, "README.md:7: none.md: there is no none.md\n"),
                         self.check("```sh\na\n```\n`b\nc`\n[g](none.md)"))

    def test_sees_a_link_between_two_stray_backticks(self) -> None:
        self.assertEqual((1, "README.md:4: none.md: there is no none.md\n"),
                         self.check("one ` here\n\n[g](none.md)\n\nand ` there"))

    def test_refuses_a_repository_without_links(self) -> None:
        (self.root / "docs/guide.md").unlink()
        self.assertEqual((1, ""), self.check("nothing"))

    def test_tells_a_page_it_cannot_read_from_a_dead_link(self) -> None:
        (self.root / "docs/latin.md").write_bytes(b"caf\xe9\n")
        self.assertEqual((2, ""), self.check("[g](docs/guide.md)"))


if __name__ == "__main__":
    unittest.main()
