"""A real cdb server for the tests, started from the repository's jar on a free port and an empty folder.

Needs Java 25 and the jar that `./gradlew shadowJar` builds: the newest in `build/libs`, or the one the environment
variable `CDB_JAR` names.
"""

import json
import os
import re
import signal
import subprocess
import time
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from pathlib import Path

import pytest

LIBS = Path(__file__).resolve().parents[2] / "build" / "libs"
# a server starts in about a second; a minute only bounds one that hangs
START_SECONDS = 60.0
SERVING = re.compile(r"^cdb serving \[.*\bport=(\d+)", re.MULTILINE)


@dataclass(frozen=True, slots=True)
class Server:
    """A running server."""

    process: subprocess.Popen[bytes]
    port: int
    folder: Path

    @property
    def url(self) -> str:
        """The address a client connects to."""
        return f"http://127.0.0.1:{self.port}"

    def execute(self, sql: str) -> dict[str, object]:
        """The JSON answer of `/exec`, with every row a query has."""
        query = urllib.parse.urlencode({"query": sql})
        with urllib.request.urlopen(f"{self.url}/exec?{query}", timeout=60) as response:
            return json.load(response)

    def kill(self) -> None:
        """Ends the server at once, as a crash does, and waits for it."""
        if self.process.poll() is None:
            os.killpg(self.process.pid, signal.SIGKILL)
        self.process.wait(timeout=30)


def pytest_configure() -> None:
    """Has SIGTERM end the run as Ctrl-C does: a server has a session of its own, so only its fixture stops it."""
    signal.signal(signal.SIGTERM, lambda *_: pytest.exit("terminated", returncode=128 + signal.SIGTERM))


def jar() -> Path:
    """The jar under test; fails the run when there is none."""
    named = os.environ.get("CDB_JAR")
    if named:
        return Path(named)
    built = sorted(LIBS.glob("cdb-*.jar"), key=lambda path: path.stat().st_mtime)
    if not built:
        pytest.exit(f"no jar in {LIBS}: run ./gradlew shadowJar", returncode=2)
    return built[-1]


def start(folder: Path, *options: str) -> Server:
    """A server on `folder`, which is empty; `options` are those of its command line."""
    log = folder / "server.log"
    command = ["java", "-Xmx512m", "--enable-native-access=ALL-UNNAMED", "-cp", str(jar()),
               "dev.marregui.cdb.CdbServe", str(folder / "data"), "0", *options]
    with log.open("wb") as output:
        process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT,
                                   start_new_session=True)
    started = time.monotonic()
    while time.monotonic() - started < START_SECONDS and process.poll() is None:
        serving = SERVING.search(log.read_text(encoding="utf-8", errors="replace"))
        if serving:
            return Server(process, int(serving.group(1)), folder)
        time.sleep(0.05)
    Server(process, 0, folder).kill()
    raise RuntimeError("the server did not start:\n" + log.read_text(encoding="utf-8", errors="replace"))


@pytest.fixture(scope="session")
def server(tmp_path_factory: pytest.TempPathFactory) -> Iterator[Server]:
    """One server for the whole run, without secrets."""
    running = start(tmp_path_factory.mktemp("server"))
    try:
        yield running
    finally:
        running.kill()


@pytest.fixture
def start_server(tmp_path: Path) -> Iterator[Callable[..., Server]]:
    """Starts one server of the test's own, with the options given."""
    running: list[Server] = []

    def started(*options: str) -> Server:
        running.append(start(tmp_path, *options))
        return running[-1]

    try:
        yield started
    finally:
        for each in running:
            each.kill()
