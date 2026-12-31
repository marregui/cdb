"""What `cdb_client/__init__.py` exports: the answers and errors of `cdb_client/client.py` against a real server, one
that dies, a relay, and a stand-in that cuts its answers or falls silent. The servers come from `conftest.py`."""

import contextlib
import http.server
import json
import re
import socket
import ssl
import subprocess
import threading
import time
import urllib.request
from collections.abc import Callable, Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlencode

import duckdb
import polars as pl
import pyarrow as pa
import pytest
from conftest import Server

import cdb_client

# its 5,000th row holds no JSON: some batches are out by then
FAILS_LATER = ("SELECT x, cast(CASE WHEN x = 5000 THEN 'no' ELSE '[]' END AS json) j"
               " FROM long_sequence(100000)")
# the same, but each batch's last value is written as the end of a stream is
FAILS_AT_A_MARKER = ("SELECT cast(CASE WHEN x = 5000 THEN 'no' ELSE '[]' END AS json) j,"
                     " CASE WHEN x % 1024 = 0 THEN 4294967295 ELSE x END n FROM long_sequence(100000)")
# minutes of rows: whatever ends it early, the query itself did not
ENDLESS = "SELECT x, x * 0.5 h FROM long_sequence(2000000000)"

# the rows read, in the ways beside `read_next_batch` and `read_all`
WAYS_TO_READ: dict[str, Callable[[pa.RecordBatchReader], int]] = {
    "metadata": lambda reader: sum(part.batch.num_rows for part in reader.iter_batches_with_custom_metadata()),
    "C stream": lambda reader: pa.RecordBatchReader.from_stream(reader).read_all().num_rows,
    "cast": lambda reader: reader.cast(pa.schema([("s", pa.string()), ("n", pa.float64())])).read_all().num_rows,
}


@dataclass(frozen=True, slots=True)
class StandIn:
    """A server that answers what a test tells it to."""

    url: str
    # set once the client has closed the connection of an answer sent whole
    closed: threading.Event = field(default_factory=threading.Event)


@contextmanager
def answering(body: bytes, *, status: int = 200, content_type: str = "application/vnd.apache.arrow.stream",
              version: str = "HTTP/1.1", chunked: bool = True, ends: bool = True,
              silent_seconds: float = 0.0, path: str | None = None) -> Iterator[StandIn]:
    """A server that answers `body` and leaves the connection open, as a server does. `ends` false: it closes the
    connection without the chunk that ends the body. `silent_seconds`: how long it waits before either."""

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = version

        def do_POST(self) -> None:
            self.rfile.read(int(self.headers["Content-Length"]))
            if path is not None and self.path != path:
                self.send_error(404)
                return
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            if chunked:
                self.send_header("Transfer-Encoding", "chunked")
            else:
                self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(b"%x\r\n%s\r\n" % (len(body), body) if chunked and body else body)
            self.wfile.flush()
            released.wait(silent_seconds)
            if not chunked or not ends:
                self.close_connection = True
                return
            self.close_connection = True
            with contextlib.suppress(TimeoutError):
                self.connection.settimeout(30)
                # a client that closes without reading all of the answer resets the connection
                with contextlib.suppress(ConnectionError):
                    self.wfile.write(b"0\r\n\r\n")
                    self.rfile.read(1)
                stand_in.closed.set()

        def log_message(self, *_: object) -> None:
            """Requests are not logged."""

    released = threading.Event()
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) as listening, ThreadPoolExecutor(1) as pool:
        stand_in = StandIn(f"http://127.0.0.1:{listening.server_port}")
        serving = pool.submit(listening.serve_forever, 0.01)
        try:
            yield stand_in
        finally:
            released.set()
            listening.shutdown()
            serving.result(timeout=30)


@contextmanager
def relay(server: Server) -> Iterator[str]:
    """The URL of a proxy that passes one request on to the server as HTTP/1.0, so that the answer has no chunks and
    ends with the connection."""

    def serve() -> None:
        with listening.accept()[0] as peer, socket.create_connection(("127.0.0.1", server.port), 30) as up:
            peer.settimeout(30)
            request = b""
            while b"\r\n\r\n" not in request:
                request += peer.recv(65536)
            head, _, body = request.partition(b"\r\n\r\n")
            length = int(re.search(rb"Content-Length: (\d+)", head).group(1))
            while len(body) < length:
                body += peer.recv(65536)
            head = head.replace(b"HTTP/1.1", b"HTTP/1.0")
            head = re.sub(rb"Host: \S+", b"Host: 127.0.0.1:%d" % server.port, head)
            up.sendall(head + b"\r\n\r\n" + body)
            # the client may leave before the end, and a query that fails resets the connection
            with contextlib.suppress(OSError):
                while piece := up.recv(65536):
                    peer.sendall(piece)

    with socket.create_server(("127.0.0.1", 0)) as listening, ThreadPoolExecutor(1) as pool:
        listening.settimeout(30)
        serving = pool.submit(serve)
        yield f"http://127.0.0.1:{listening.getsockname()[1]}"
        serving.result(timeout=60)


def streams(server: Server) -> int:
    """The Arrow streams the server is sending."""
    with urllib.request.urlopen(f"{server.url}/metrics", timeout=30) as response:
        text = response.read().decode("utf-8")
    return int(re.search(r"^cdb_arrow_streams (\d+)$", text, re.MULTILINE).group(1))


def await_streams(server: Server, count: int) -> None:
    """Returns once the server sends `count` streams, well before it would give one up for its client's silence."""
    started = time.monotonic()
    while (sent := streams(server)) != count:
        assert time.monotonic() - started < 20, f"{sent} streams, not {count}"
        time.sleep(0.02)


def three_batches() -> tuple[bytes, list[int]]:
    """A stream of three batches, and where each of its messages ends. Each batch's last value is written as the end
    of a stream is."""
    sink = pa.BufferOutputStream()
    ends = []
    batch = pa.record_batch({"s": pa.array(["a", "", None]), "n": pa.array([1, 2, 4294967295])})
    with pa.ipc.new_stream(sink, batch.schema) as stream:
        ends.append(sink.tell())
        for _ in range(3):
            stream.write_batch(batch)
            ends.append(sink.tell())
    return sink.getvalue().to_pybytes(), ends


def test_reads_batch_by_batch(server: Server) -> None:
    reader = cdb_client.connect(server.url).reader("SELECT x FROM long_sequence(5000)")

    assert reader.schema == pa.schema([("x", pa.int64())])
    sizes = [batch.num_rows for batch in reader]
    assert len(sizes) > 1
    assert max(sizes) <= 1024
    assert sum(sizes) == 5000


def test_reads_a_table_without_rows(server: Server) -> None:
    table = cdb_client.connect(server.url).table("SELECT x, 'a' s FROM long_sequence(10) WHERE x > 10")

    assert table.num_rows == 0
    assert table.schema == pa.schema([("x", pa.int64()), ("s", pa.string())])


@pytest.mark.parametrize(("enabled", "path"), ((False, "/arrow"), (True, "/arrow?symbol_dictionary=true")))
def test_client_requests_dictionaries_only_when_enabled(enabled: bool, path: str) -> None:
    body, _ = three_batches()
    with answering(body, path=path) as stand_in:
        client = cdb_client.connect(stand_in.url, **({"symbol_dictionary": True} if enabled else {}))
        assert client.table("SELECT 1").num_rows == 9


def test_tools_read_replacement_dictionaries_from_a_stream() -> None:
    first = pa.record_batch({"s": pa.array(["é", None, "é"], type=pa.string()).dictionary_encode()})
    last = pa.record_batch({"s": pa.array(["", None], type=pa.string()).dictionary_encode()})
    sink = pa.BufferOutputStream()
    with pa.ipc.new_stream(sink, first.schema) as stream:
        stream.write_batch(first)
        stream.write_batch(last)
    with answering(sink.getvalue().to_pybytes(), path="/arrow?symbol_dictionary=true") as stand_in:
        client = cdb_client.connect(stand_in.url, symbol_dictionary=True)
        _assert_tools_read_symbols(client, "SELECT 1", ["é", None, "é", "", None])


def test_arrow_symbol_dictionaries_are_opt_in_and_keep_the_rows(server: Server) -> None:
    sql = ("SELECT cast(CASE WHEN x % 3 = 0 THEN null WHEN x < 1025 THEN 'é' ELSE '' END AS SYMBOL) s,"
           " cast(CASE WHEN x % 2 = 0 THEN 'even' ELSE 'odd' END AS SYMBOL) side"
           " FROM long_sequence(2050)")
    plain = cdb_client.connect(server.url).table(sql)
    assert all(pa.types.is_string(field.type) for field in plain.schema)

    url = f"{server.url}/arrow?" + urlencode({"query": sql, "symbol_dictionary": "true"})
    with urllib.request.urlopen(url, timeout=30) as response, pa.ipc.open_stream(response) as reader:
        encoded = reader.read_all()
    assert all(pa.types.is_dictionary(field.type) for field in encoded.schema)
    assert encoded.to_pydict() == plain.to_pydict()
    client = cdb_client.connect(server.url, symbol_dictionary=True)
    _assert_tools_read_symbols(client, sql, plain["s"].to_pylist())


def test_arrow_symbol_encodings_hold_as_cardinality_and_nulls_change(server: Server) -> None:
    sql = ("SELECT cast(CASE WHEN x <= 1024 THEN 'repeat' WHEN x <= 2048 THEN null"
           " ELSE 'value-' || x END AS SYMBOL) s,"
           " cast(CASE WHEN x <= 1024 THEN 'value-' || x ELSE 'repeat' END AS SYMBOL) plain_symbol,"
           " CASE WHEN x <= 1024 THEN true WHEN x <= 2048 THEN null ELSE false END flag"
           " FROM long_sequence(3072)")
    client = cdb_client.connect(server.url, symbol_dictionary=True)
    with client.reader(sql) as reader:
        assert pa.types.is_dictionary(reader.schema.field("s").type)
        assert reader.schema.field("plain_symbol").type == pa.string()
        assert reader.schema.field("flag").type == pa.bool_()
        first, middle, last = list(reader)

    assert first["s"].to_pylist() == ["repeat"] * 1024
    assert middle["s"].to_pylist() == [None] * 1024
    assert last["s"].to_pylist() == [f"value-{x}" for x in range(2049, 3073)]
    assert first["plain_symbol"].to_pylist() == [f"value-{x}" for x in range(1, 1025)]
    assert middle["plain_symbol"].to_pylist() == ["repeat"] * 1024
    assert last["plain_symbol"].to_pylist() == ["repeat"] * 1024
    assert first["flag"].to_pylist() == [True] * 1024
    assert middle["flag"].to_pylist() == [None] * 1024
    assert last["flag"].to_pylist() == [False] * 1024


def test_arrow_symbol_dictionary_uses_unique_wire_values(server: Server) -> None:
    sql = ("SELECT cast(substring(e, 1, 1) || 'aaaaaaaaaaaa' AS SYMBOL) s FROM ("
           "SELECT CASE WHEN x % 2 = 0 THEN '\N{EARTH GLOBE EUROPE-AFRICA}'"
           " ELSE '\N{SLIGHTLY SMILING FACE}' END e FROM long_sequence(2050))")
    plain = cdb_client.connect(server.url).table(sql)
    assert plain["s"].to_pylist() == ["?aaaaaaaaaaaa"] * 2050

    client = cdb_client.connect(server.url, symbol_dictionary=True)
    _assert_tools_read_symbols(client, sql, plain["s"].to_pylist())
    groups = client.table(sql).group_by("s").aggregate([("s", "count")])
    assert groups.to_pylist() == [{"s": "?aaaaaaaaaaaa", "s_count": 2050}]


def test_arrow_symbol_dictionary_preserves_distinct_symbols_with_equal_hashes(server: Server) -> None:
    # Each part has the same Java String hash, but each resulting symbol has different text.
    parts = ["CASE WHEN floor((x - 1) / " + str(2**bit) + ") % 2 = 0 THEN 'Aa' ELSE 'BB' END"
             for bit in range(6)]
    sql = "SELECT cast(" + " || ".join(f"({part})" for part in parts) + " AS SYMBOL) s FROM long_sequence(2048)"
    plain = cdb_client.connect(server.url).table(sql)["s"].to_pylist()
    assert len(set(plain)) == 64

    client = cdb_client.connect(server.url, symbol_dictionary=True)
    _assert_tools_read_symbols(client, sql, plain)


def test_arrow_keeps_dictionaries_after_a_short_null_partition(server: Server) -> None:
    server.execute("CREATE TABLE sparse_symbols (ts TIMESTAMP, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY")
    server.execute("INSERT INTO sparse_symbols VALUES ('2026-01-01T00:00:00Z', null)")
    server.execute("INSERT INTO sparse_symbols SELECT '2026-01-02T00:00:00Z'::timestamp, 'repeat'"
                   " FROM long_sequence(2048)")
    client = cdb_client.connect(server.url, symbol_dictionary=True)
    _assert_tools_read_symbols(client, "SELECT s FROM sparse_symbols", [None] + ["repeat"] * 2048)


def test_arrow_keeps_dictionaries_after_a_full_sparse_batch(server: Server) -> None:
    sql = ("SELECT cast(CASE WHEN x <= 1023 THEN null ELSE 'repeated-text' END AS SYMBOL) s"
           " FROM long_sequence(4096)")
    client = cdb_client.connect(server.url, symbol_dictionary=True)
    _assert_tools_read_symbols(client, sql, [None] * 1023 + ["repeated-text"] * 3073)


def test_arrow_uses_plain_symbols_without_rows(server: Server) -> None:
    client = cdb_client.connect(server.url, symbol_dictionary=True)
    table = client.table("SELECT cast(null AS SYMBOL) s FROM long_sequence(10) WHERE x > 10")

    assert table.schema.field("s").type == pa.string()
    assert table.num_rows == 0


def test_arrow_dictionary_reads_a_wide_symbol_with_a_small_budget(start_server: Callable[..., Server]) -> None:
    server = start_server()
    server.execute("CREATE TABLE wide_symbol (s SYMBOL)")
    piece = "x" * 187_500
    expression = "$1"
    for _ in range(6):
        expression = f"({expression} || {expression})"
    body = json.dumps({"sql": f"INSERT INTO wide_symbol VALUES ({expression})", "params": [piece]}).encode()
    request = urllib.request.Request(f"{server.url}/query", data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        assert response.status == 200
    server.kill()

    server = start_server("--query-memory", "20m")
    sql = "SELECT s FROM wide_symbol"
    plain = cdb_client.connect(server.url).table(sql)
    encoded = cdb_client.connect(server.url, symbol_dictionary=True).table(sql)
    assert pa.types.is_dictionary(encoded.schema.field("s").type)
    assert encoded["s"].to_pylist() == plain["s"].to_pylist() == [piece * 64]
    server.kill()

    server = start_server("--query-memory", "9m")
    for dictionary in (False, True):
        with pytest.raises(cdb_client.CdbError, match="cannot hold the query's rows in memory") as caught:
            cdb_client.connect(server.url, symbol_dictionary=dictionary).table(sql)
        assert caught.value.status == 400


def _assert_tools_read_symbols(client: cdb_client.Client, sql: str, expected: list[str | None]) -> None:
    table = client.table(sql)
    assert pa.types.is_dictionary(table.schema.field("s").type)
    series = table.to_pandas()["s"]
    assert series.astype(object).where(series.notna(), None).tolist() == expected

    with client.reader(sql) as reader:
        assert pl.from_arrow(reader)["s"].to_list() == expected

    with duckdb.connect() as db, client.reader(sql) as reader:
        assert db.from_arrow(reader).project("s").fetchall() == [(value,) for value in expected]


def test_an_error_has_the_servers_message_status_and_position(server: Server) -> None:
    sql = "SELECT '\N{EARTH GLOBE EUROPE-AFRICA} é', nope FROM long_sequence(1)"
    with pytest.raises(cdb_client.CdbError) as caught:
        cdb_client.connect(server.url).reader(sql)

    assert str(caught.value) == caught.value.message
    assert "nope" in caught.value.message
    assert caught.value.status == 400
    assert caught.value.position == sql.index("nope")


def test_a_statement_without_text_or_that_changes_the_store_is_refused(server: Server) -> None:
    client = cdb_client.connect(server.url)
    for sql in ("", "  ", "CREATE TABLE refused (n LONG)"):
        with pytest.raises(cdb_client.CdbError) as caught:
            client.table(sql)
        assert caught.value.status == 400, sql
        assert caught.value.position is None, sql
    with pytest.raises(cdb_client.CdbError):
        client.table("SELECT * FROM refused")


def test_secrets_open_the_server(start_server: Callable[..., Server], tmp_path_factory: pytest.TempPathFactory) -> None:
    folder = tmp_path_factory.mktemp("auth")
    guarded = start_server("--auth-dir", str(folder))
    for name in ("secret", "secret.readonly"):
        secret = (folder / name).read_text(encoding="utf-8").strip()
        client = cdb_client.connect(guarded.url, secret)
        assert client.table("SELECT 1 n").to_pydict() == {"n": [1]}
        assert secret not in repr(client)
    for wrong in (None, "0" * 64):
        with pytest.raises(cdb_client.CdbError) as caught:
            cdb_client.connect(guarded.url, wrong).table("SELECT 1 n")
        assert caught.value.status == 401


def test_a_query_that_fails_later_raises(server: Server) -> None:
    client = cdb_client.connect(server.url)
    with pytest.raises(cdb_client.CdbError):
        client.table(FAILS_LATER)

    reader = client.reader(FAILS_LATER)
    rows = 0
    with pytest.raises(cdb_client.CdbError):
        for batch in reader:
            rows += batch.num_rows
    assert 0 < rows < 5000


def test_a_server_killed_later_raises(start_server: Callable[..., Server]) -> None:
    doomed = start_server()
    client = cdb_client.connect(doomed.url)
    reader = client.reader(ENDLESS)
    assert reader.read_next_batch().num_rows > 0
    with ThreadPoolExecutor(1) as pool:
        # another query read whole, so that the server dies under a read as well as between two
        whole = pool.submit(client.table, ENDLESS)
        time.sleep(0.5)
        doomed.kill()
        with pytest.raises(cdb_client.CdbError):
            whole.result(timeout=60)
    with pytest.raises(cdb_client.CdbError):
        for _ in reader:
            pass
    with pytest.raises(cdb_client.CdbError) as caught:
        client.table("SELECT 1")
    assert caught.value.status is None


def test_a_reader_left_early_ends_its_query(server: Server) -> None:
    client = cdb_client.connect(server.url)

    def close(reader: pa.RecordBatchReader) -> None:
        reader.close()
        reader.close()

    def leave(reader: pa.RecordBatchReader) -> None:
        with reader:
            pass

    def fail(reader: pa.RecordBatchReader) -> None:
        with contextlib.suppress(KeyError), reader:
            raise KeyError

    for end in (close, leave, fail):
        for batches in (0, 1, 3):
            # the reader is named to the end of the loop: what ends the query is not that nothing refers to it
            reader = client.reader(ENDLESS)
            for _ in range(batches):
                assert reader.read_next_batch().num_rows > 0
            await_streams(server, 1)
            end(reader)
            await_streams(server, 0)
            for read in (reader.read_next_batch, reader.read_all):
                with pytest.raises(cdb_client.CdbError, match="closed"):
                    read()
    reader = client.reader(ENDLESS)
    assert reader.read_next_batch().num_rows > 0
    del reader
    await_streams(server, 0)


def test_a_reader_closed_by_another_thread_raises() -> None:
    whole, ends = three_batches()
    with answering(whole[:ends[1]], silent_seconds=30) as stand_in:
        reader = cdb_client.connect(stand_in.url).reader("any")
        assert reader.read_next_batch().num_rows == 3
        with ThreadPoolExecutor(1) as pool:
            waiting = pool.submit(reader.read_next_batch)
            time.sleep(0.2)
            started = time.monotonic()
            reader.close()
            with pytest.raises(cdb_client.CdbError, match="closed"):
                waiting.result(timeout=20)
        assert time.monotonic() - started < 10


def test_threads_share_a_reader(server: Server) -> None:
    reader = cdb_client.connect(server.url).reader("SELECT x FROM long_sequence(300000)")

    def take(_: int) -> int:
        return sum(sum(batch.column(0).to_pylist()) for batch in reader)

    with ThreadPoolExecutor(4) as pool:
        assert sum(pool.map(take, range(4), timeout=60)) == 300000 * 300001 // 2


def test_answers_left_one_after_another_are_not_refused(server: Server) -> None:
    client = cdb_client.connect(server.url)
    with contextlib.ExitStack() as others:
        # one place is left of the 16, so each answer needs that of the one before
        for _ in range(15):
            others.enter_context(client.reader(ENDLESS))
        for _ in range(100):
            with client.reader(ENDLESS) as reader:
                assert reader.read_next_batch().num_rows > 0


def test_an_answers_connection_closes_with_it() -> None:
    whole, ends = three_batches()
    with answering(whole) as stand_in:
        reader = cdb_client.connect(stand_in.url).reader("any")
        assert sum(batch.num_rows for batch in reader) == 9
        assert stand_in.closed.wait(10)
        # the end of the rows stays their end
        assert list(reader) == []
        assert reader.read_all().num_rows == 0
        reader.close()
    with answering(whole) as stand_in:
        reader = cdb_client.connect(stand_in.url).reader("any")
        assert reader.read_all().num_rows == 9
        assert stand_in.closed.wait(10)
    for name, read in WAYS_TO_READ.items():
        # the reader is named to the end of the block: what closes the connection is not that nothing refers to it
        with answering(whole) as stand_in:
            reader = cdb_client.connect(stand_in.url).reader("any")
            assert read(reader) == 9, name
            assert stand_in.closed.wait(10), name
            assert reader.read_all().num_rows == 0, name
        # the bytes of a third batch that is none
        with answering(whole[:ends[2]] + b"no batch at all") as stand_in:
            reader = cdb_client.connect(stand_in.url).reader("any")
            with pytest.raises((cdb_client.CdbError, OSError, pa.ArrowInvalid)):
                read(reader)
            assert stand_in.closed.wait(10), name
    refusal = b'{"query":"any","error":"no","position":-1}'
    for status, content_type, body in ((400, "application/json", refusal), (200, "text/html", b"<p>hello</p>"),
                                       (200, "application/vnd.apache.arrow.stream", b"not a stream at all")):
        with answering(body, status=status, content_type=content_type) as stand_in:
            # the error is named to the end of the block, and with it all it refers to
            with pytest.raises(cdb_client.CdbError) as caught:
                cdb_client.connect(stand_in.url).reader("any")
            assert stand_in.closed.wait(10), body
            assert caught.value.status == status


def test_an_answer_cut_anywhere_raises() -> None:
    whole, ends = three_batches()
    with answering(whole) as stand_in:
        assert cdb_client.connect(stand_in.url).table("any").num_rows == 9
    for size in sorted({*range(0, len(whole), 40), *ends, *range(len(whole) - 9, len(whole))}):
        for ended in (True, False):
            with answering(whole[:size], ends=ended) as stand_in, pytest.raises(cdb_client.CdbError):
                cdb_client.connect(stand_in.url).table("any")
    # all of the rows, but not the end HTTP puts after them
    with answering(whole, ends=False) as stand_in, pytest.raises(cdb_client.CdbError):
        cdb_client.connect(stand_in.url).table("any")
    with answering(whole + b"x") as stand_in, pytest.raises(cdb_client.CdbError):
        cdb_client.connect(stand_in.url).table("any")


def test_an_answer_without_chunks_is_refused(server: Server) -> None:
    whole, _ = three_batches()
    for version, chunked in (("HTTP/1.0", False), ("HTTP/1.0", True), ("HTTP/1.1", False)):
        with answering(whole, version=version, chunked=chunked) as stand_in:
            with pytest.raises(cdb_client.CdbError, match="proxy"):
                cdb_client.connect(stand_in.url).table("any")
    for sql in (FAILS_AT_A_MARKER, "SELECT 1 n"):
        with relay(server) as url, pytest.raises(cdb_client.CdbError, match="proxy"):
            cdb_client.connect(url).table(sql)
    with pytest.raises(cdb_client.CdbError, match="ended before"):
        cdb_client.connect(server.url).table(FAILS_AT_A_MARKER)


def test_https_is_checked_against_the_authority_given(start_server: Callable[..., Server],
                                                      tmp_path_factory: pytest.TempPathFactory) -> None:
    folder = tmp_path_factory.mktemp("tls")
    keystore = ("-alias", "cdb", "-keystore", str(folder / "keystore.p12"), "-storepass", "for-tests")
    (folder / "keystore.password").write_text("for-tests", encoding="utf-8")
    authority = folder / "cdb.pem"
    for command in (("-genkeypair", *keystore, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=cdb",
                     "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12"),
                    ("-exportcert", "-rfc", *keystore, "-file", str(authority))):
        subprocess.run(("keytool", *command), check=True, capture_output=True, timeout=60)
    guarded = start_server("--tls-dir", str(folder))
    url = guarded.url.replace("http://", "https://")

    client = cdb_client.connect(url, tls=ssl.create_default_context(cafile=str(authority)))
    assert client.table("SELECT x FROM long_sequence(5000)").num_rows == 5000
    with client.reader(ENDLESS) as reader:
        assert reader.read_next_batch().num_rows > 0
    with pytest.raises(cdb_client.CdbError, match="certificate"):
        cdb_client.connect(url).table("SELECT 1")


def test_a_silent_server_raises_within_the_timeout() -> None:
    whole, ends = three_batches()
    with answering(whole[:ends[1]], silent_seconds=30) as stand_in:
        reader = cdb_client.connect(stand_in.url, timeout_seconds=0.5).reader("any")
        started = time.monotonic()
        with pytest.raises(cdb_client.CdbError, match="timeoutSeconds=0.5"):
            reader.read_all()
        assert time.monotonic() - started < 10


def test_another_servers_answer_raises() -> None:
    for status, content_type, body in ((200, "application/json", b"{}"), (502, "text/html", b"<p>bad gateway</p>"),
                                       (500, "application/json", b"[]"), (200, "application/vnd.apache.arrow.stream",
                                                                          b"not a stream at all")):
        with answering(body, status=status, content_type=content_type) as stand_in:
            with pytest.raises(cdb_client.CdbError) as caught:
                cdb_client.connect(stand_in.url).table("any")
        assert caught.value.status == status, body


def test_refuses_an_address_or_a_secret_that_cannot_be_one() -> None:
    for url in ("127.0.0.1:9000", "ftp://host", "http://", "http://host/path", "http://me:word@host", "http://host?a",
                "http://host:0", "http://host:70000", "http://host:port", "http://a..b", "http://" + "a" * 64,
                "http://" + ".".join(["a" * 60] * 5), "http://\N{LATIN SMALL LETTER E WITH ACUTE}\0", "http://a b",
                "http://ho\nst", "http://a%20b", "http://[::zz]"):
        with pytest.raises(ValueError):
            cdb_client.connect(url)
    for secret in ("", "abc\n", "a b", "é"):
        with pytest.raises(ValueError) as caught:
            cdb_client.connect("http://host", secret)
        assert not secret or secret not in str(caught.value)
    for seconds in (0, -1, float("nan"), float("inf"), 1e10, 2 ** 31 / 1000):
        with pytest.raises(ValueError):
            cdb_client.connect("http://host", timeout_seconds=seconds)
    assert cdb_client.connect("https://host").port == 443
    assert cdb_client.connect("http://[::1]:9000").host == "::1"
    assert cdb_client.connect("http://b\N{LATIN SMALL LETTER U WITH DIAERESIS}cher.example").host == (
        "xn--bcher-kva.example")


def test_the_longest_timeout_is_one_a_socket_takes(server: Server) -> None:
    client = cdb_client.connect(server.url, timeout_seconds=(2 ** 31 - 1) // 1000)
    assert client.table("SELECT 1 n").num_rows == 1
