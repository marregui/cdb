"""Checks that every local link, anchor and picture of the repository's Markdown pages exists.

Usage: python3 -I tools/docs/links.py [<checkout>]; the checkout is the one that holds this file unless given.

A target must be a file git tracks or would add, in the spelling of its name, so a link that works only on the machine
of its author, or only where file names ignore case, is a fault. An anchor must be one GitHub makes from a heading of
the page. Addresses on the web are not asked. Checked are links and pictures written in place, the definitions of
reference links, that each [text][label] has its definition, and the src, srcset and href of HTML. A [label] alone
without a definition is plain text, and no fault.

Exit codes: 0 all exist, 1 at least one does not or no page has a link, 2 the arguments are wrong, git does not
answer or a page cannot be read.
"""

import argparse
import re
import subprocess
import sys
from collections import Counter
from collections.abc import Iterator, Sequence
from dataclasses import dataclass
from html import unescape
from pathlib import Path
from posixpath import dirname, join, normpath
from urllib.parse import unquote

FENCE = re.compile(r"^[ >]*(`{3,}|~{3,})")
# a code span ends within its paragraph: a stray backtick opens none
CODE = re.compile(r"(`+)(?!`)(?:(?!\n[ \t]*\n).)+?(?<!`)\1(?!`)", re.DOTALL)
PLACE = r"(?:<([^<>\n]+)>|([^)\s<>]+))"
TITLE = r"(?:\s+(?:\"[^\"]*\"|'[^']*'|\([^()]*\)))?"
# the end of [text](target "title"); the text may hold a picture, whose own target is then found before it
TARGET = re.compile(rf"\]\(\s*(?:{PLACE}{TITLE})?\s*\)")
# [label]: target "title", on a line of its own or in a quote
DEFINITION = re.compile(rf"^[ >]*\[([^\]]+)\]:\s*{PLACE}{TITLE}[ \t]*$", re.MULTILINE)
# [text][label], and [label][]
REFERENCE = re.compile(r"(?<!\\)\[([^\[\]]+)\]\[([^\[\]]*)\]")
# [![text](picture)][label]: the text of the link is a picture
PICTURE_REFERENCE = re.compile(r"[)\]]\]\[([^\[\]]+)\]")
TAG = re.compile(r"<[a-z](?:\"[^\"]*\"|'[^']*'|[^\"'<>])*>", re.IGNORECASE)
ATTRIBUTE = re.compile(r"\s(src|href|srcset)\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'>]+))", re.IGNORECASE)
ELSEWHERE = re.compile(r"[a-z][a-z0-9+.-]*:|//", re.IGNORECASE)
# a heading after its marks, or over its line of = or -
HEADING = re.compile(r"^(?:#{1,6}\s+(.*?)\s*#*|([^\s#>|*-].*)\n(?:=+|-+)[ \t]*)$", re.MULTILINE)
LINKED = re.compile(r"!?\[([^\]]*)\]\([^)]*\)")
NOT_IN_ANCHOR = re.compile(r"[^\w\- ]")
GIT_SECONDS = 60


@dataclass(frozen=True, slots=True)
class Fault:
    """A link of a page that leads nowhere."""

    page: str
    line: int
    target: str
    reason: str

    def __str__(self) -> str:
        return f"{self.page}:{self.line}: {self.target}: {self.reason}"


def without_fences(text: str) -> str:
    """The page with the lines of its code blocks emptied, so the numbers of the other lines stay."""
    lines = []
    fence = ""
    for line in text.split("\n"):
        found = FENCE.match(line)
        if fence:
            lines.append("")
            if found and found[1].startswith(fence) and line.strip(" >") == found[1]:
                fence = ""
        elif found:
            lines.append("")
            fence = found[1]
        else:
            lines.append(line)
    return "\n".join(lines)


def anchors(text: str) -> frozenset[str]:
    """The anchors GitHub gives the headings of a page; a heading that repeats gets -1, -2 and so on."""
    seen: Counter[str] = Counter()
    found = set()
    for marked, underlined in HEADING.findall(without_fences(text)):
        heading = marked or underlined
        anchor = NOT_IN_ANCHOR.sub("", LINKED.sub(r"\1", heading).lower()).replace(" ", "-")
        found.add(f"{anchor}-{seen[anchor]}" if seen[anchor] else anchor)
        seen[anchor] += 1
    return frozenset(found)


def without_code(text: str) -> str:
    """The page without its code; what is emptied keeps its line ends, for the numbers of the lines after it."""
    return CODE.sub(lambda code: "`" + "\n" * code[0].count("\n"), without_fences(text))


def targets(prose: str) -> Iterator[tuple[int, str]]:
    """The line and the target of each link, picture, definition and HTML attribute of a page without its code."""
    places = [(found.start(), found[1] or found[2] or "") for found in TARGET.finditer(prose)]
    places += [(found.start(1), found[2] or found[3]) for found in DEFINITION.finditer(prose)]
    places += [(tag.start() + found.start() + 1, target) for tag in TAG.finditer(prose)
               for found in ATTRIBUTE.finditer(tag[0]) for target in attribute_targets(found)]
    for start, target in sorted(places):
        yield prose.count("\n", 0, start) + 1, target


def attribute_targets(attribute: re.Match[str]) -> list[str]:
    """The targets an HTML attribute names: one, or those of a srcset without their widths."""
    value = unescape(attribute[2] or attribute[3] or attribute[4] or "")
    if attribute[1].lower() != "srcset":
        return [value]
    return [words[0] if (words := part.split()) else "" for part in value.split(",")]


def undefined(prose: str) -> Iterator[tuple[int, str]]:
    """The line and the label of each reference link whose label the page does not define."""
    defined = {same_label(found[1]) for found in DEFINITION.finditer(prose)}
    uses = {found.start(2): found[2] or found[1] for found in REFERENCE.finditer(prose)}
    uses.update((found.start(1), found[1]) for found in PICTURE_REFERENCE.finditer(prose))
    for start, label in sorted(uses.items()):
        if same_label(label) not in defined:
            yield prose.count("\n", 0, start) + 1, label


def same_label(label: str) -> str:
    """A label as it is compared: without regard to case, and to how much space parts its words."""
    return " ".join(label.split()).casefold()


def read_page(path: Path) -> str:
    """The text of a page; one that is not UTF-8 is an OSError that names it."""
    try:
        return path.read_text(encoding="utf-8")
    except UnicodeDecodeError as error:
        raise OSError(f"{path} is not UTF-8: {error}") from error


def check(root: Path, files: Sequence[str]) -> tuple[int, list[Fault]]:
    """The number of local links in the Markdown files among `files`, and those that lead nowhere."""
    folders = {str(folder) for file in files for folder in Path(file).parents}
    known = folders.union(files)
    pages = {file: read_page(root / file) for file in files if file.endswith(".md")}
    anchors_by_page = {page: anchors(text) for page, text in pages.items()}
    count = 0
    faults = []
    for page, text in pages.items():
        prose = without_code(text)
        for line, label in undefined(prose):
            count += 1
            faults.append(Fault(page, line, f"[{label}]", "the page does not define this label"))
        for line, target in targets(prose):
            if ELSEWHERE.match(target):
                continue
            count += 1
            if target in {"", "#"}:
                faults.append(Fault(page, line, f"({target})", "the link names no target"))
                continue
            path, _, anchor = unquote(target).partition("#")
            file = normpath(join(dirname(page), path)) if path else page
            if file not in known:
                faults.append(Fault(page, line, target, f"there is no {file}"))
            elif anchor and file in folders:
                faults.append(Fault(page, line, target, f"{file} is a folder, which has no headings"))
            elif anchor and file in pages and anchor not in anchors_by_page[file]:
                faults.append(Fault(page, line, target, f"{file} has no heading for #{anchor}"))
    return count, faults


def repository_files(root: Path) -> list[str]:
    """The files of the checkout that git tracks or would add, without those deleted from it."""
    listed = subprocess.run(["git", "-C", str(root), "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                            check=True, capture_output=True, text=True, encoding="utf-8", timeout=GIT_SECONDS).stdout
    return sorted({file for file in listed.split("\0") if file and (root / file).exists()})


def main(argv: Sequence[str] | None = None) -> int:
    """Check the checkout and print its faults, one a line."""
    parser = argparse.ArgumentParser(description="Checks the local links, anchors and pictures of the Markdown pages.")
    parser.add_argument("checkout", nargs="?", type=Path, default=Path(__file__).resolve().parents[2],
                        help="the checkout to check; the one that holds this file unless given")
    root = parser.parse_args(argv).checkout
    try:
        count, faults = check(root, repository_files(root))
    except (OSError, subprocess.SubprocessError) as error:
        print(f"cannot read the files of {root}: {error}", file=sys.stderr)
        return 2
    for fault in faults:
        print(fault)
    print(f"{count} local links, {len(faults)} lead nowhere", file=sys.stderr)
    return 1 if faults or not count else 0


if __name__ == "__main__":
    sys.exit(main())
