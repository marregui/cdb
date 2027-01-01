"""Reads query results of a cdb server as Arrow data, over the server's `/arrow` endpoint.

`connect` gives a `Client`; its `reader` hands a result over batch by batch and its `table` whole. What goes wrong, on
the server or on the way, is a `CdbError`: a result is never cut short in silence. Holds no files and logs nothing.
"""

import contextlib
import http.client
import ipaddress
import json
import re
import socket
import ssl
import threading
from collections.abc import Callable
from dataclasses import dataclass, field
from urllib.parse import urlsplit

import pyarrow as pa

ARROW_STREAM = "application/vnd.apache.arrow.stream"
# http.client's number for HTTP/1.1
HTTP_1_1 = 11
# the server gives a query up after 60 s without a batch; its answer has 30 s more to arrive
DEFAULT_TIMEOUT_SECONDS = 90.0
# 24 days: the operating system counts a socket's wait in milliseconds, in 31 bits
MAX_TIMEOUT_SECONDS = (2 ** 31 - 1) // 1000
# an error's answer repeats the statement, which the server bounds; more than this is no answer of cdb's
MAX_ERROR_BYTES = 16 << 20
# the most a name may have in DNS
MAX_HOST_LENGTH = 253
# no host's name has an underscore by the book, but container networks give such names
HOST = re.compile(r"[A-Za-z0-9._-]+")


class CdbError(Exception):
    """A query the server refused or could not finish, or a connection that failed.

    `message` is the server's own text where it sent one. `status` is the HTTP status, None when no answer came.
    `position` is the index in the statement the error points at, None when it points at none.
    """

    def __init__(self, message: str, status: int | None = None, position: int | None = None) -> None:
        super().__init__(message)
        self.message = message
        self.status = status
        self.position = position


@dataclass(frozen=True, slots=True)
class Client:
    """A cdb server and how to reach it, made by `connect`. Every query has a connection of its own, so threads may
    share one client."""

    host: str
    port: int
    tls: ssl.SSLContext | None
    secret: str | None = field(repr=False)
    timeout_seconds: float
    symbol_dictionary: bool = field(default=False, kw_only=True)

    def reader(self, sql: str) -> pa.RecordBatchReader:
        """The rows of a query as they arrive, one batch in memory at a time.

        Raises `CdbError` when the server refuses the query, and from the reader itself when the query or the
        connection fails later or the reader is closed. The reader's `close`, the end of a `with` over it, the end of
        its rows and any failure close the connection at once, and the server ends the query when it next has a batch to
        send.
        """
        connection = self._connection()
        try:
            connection.connect()
            # kept here, as the connection lets go of its socket when the answer is the last on it
            peer = connection.sock
            return _Reader(_Source(connection, peer, self._ask(connection, sql), self.timeout_seconds))
        except (OSError, http.client.HTTPException, pa.ArrowInvalid) as error:
            connection.close()
            raise _broken(error, self.timeout_seconds) from error
        except BaseException:
            connection.close()
            raise

    def table(self, sql: str) -> pa.Table:
        """All the rows of a query, in memory. Raises `CdbError` when any of them could not be had."""
        with self.reader(sql) as reader:
            return reader.read_all()

    def _ask(self, connection: http.client.HTTPConnection, sql: str) -> http.client.HTTPResponse:
        headers = {"Content-Type": "application/json"}
        if self.secret is not None:
            headers["Authorization"] = f"Bearer {self.secret}"
        path = "/arrow?symbol_dictionary=true" if self.symbol_dictionary else "/arrow"
        connection.request("POST", path, json.dumps({"sql": sql}).encode("utf-8"), headers)
        response = connection.getresponse()
        if response.status != http.client.OK:
            with response:
                raise _refusal(response.status, response.read(MAX_ERROR_BYTES))
        if response.headers.get_content_type() != ARROW_STREAM:
            response.close()
            raise CdbError(f"the answer is not an Arrow stream [contentType={response.headers.get_content_type()}]",
                           response.status)
        if response.version != HTTP_1_1 or not response.chunked:
            response.close()
            raise CdbError("a proxy on the way took the chunks off the answer, so its end cannot be told from a cut:"
                           " reach the server directly, or through one that passes HTTP/1.1 on", response.status)
        return response

    def _connection(self) -> http.client.HTTPConnection:
        if self.tls is None:
            return http.client.HTTPConnection(self.host, self.port, timeout=self.timeout_seconds)
        return http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout_seconds, context=self.tls)


class _Source:
    """The body of an answer as the file pyarrow reads. pyarrow never asks for more than the stream has, and takes a
    body that ends between two batches for a complete one: a body that ends sooner than asked is an error here."""

    def __init__(self, connection: http.client.HTTPConnection, peer: socket.socket,
                 response: http.client.HTTPResponse, timeout_seconds: float) -> None:
        self.closed = False
        self.timeout_seconds = timeout_seconds
        self._connection = connection
        self._peer = peer
        # held by the thread that reads, so that no other closes the response under it
        self._reading = threading.Lock()
        self._response = response

    def __del__(self) -> None:
        self.close()

    def close(self) -> None:
        """Closes the connection, also while another thread reads from it; again, does nothing."""
        self.closed = True
        # wakes the thread that waits for the server; fails when the connection is gone already
        with contextlib.suppress(OSError):
            self._peer.shutdown(socket.SHUT_RDWR)
        with self._reading:
            self._response.close()
            self._connection.close()

    def read(self, size: int = -1) -> bytes:
        """The next `size` bytes, or all that is left when negative. Raises `CdbError` when the body has fewer, the
        connection fails or the source is closed."""
        data = self._next(size)
        if len(data) < size:
            raise _cut()
        return data

    def require_end(self) -> None:
        """Raises `CdbError` unless the body ends here, with the mark HTTP puts at its end."""
        if self._next(1):
            raise CdbError("the answer goes on after the end of its rows", http.client.OK)

    def _next(self, size: int) -> bytes:
        with self._reading:
            try:
                data = b"" if self.closed else self._response.read(None if size < 0 else size)
            except (OSError, http.client.HTTPException, ValueError) as error:
                raise _closed() if self.closed else _broken(error, self.timeout_seconds) from error
            if self.closed:
                raise _closed()
            return data


class _Reader(pa.ipc.RecordBatchStreamReader):
    """A stream's batches, which closes the connection at their end, at a failure and when told to."""

    def __init__(self, source: _Source) -> None:
        super().__init__(source)
        self._ended = False
        # held by the thread that reads, as pyarrow's reader is made for one at a time
        self._reading = threading.Lock()
        self._source = source

    def __arrow_c_stream__(self, requested_schema: object = None) -> object:
        return self._passed_on().__arrow_c_stream__(requested_schema)

    def cast(self, target_schema: pa.Schema) -> pa.RecordBatchReader:
        """The rows not read yet, with their values as the types of `target_schema`. Closing the reader this returns
        does not close this one, which holds the connection: keep this one in the `with`."""
        return self._passed_on().cast(target_schema)

    def close(self) -> None:
        """Closes the connection, which ends the query; again, does nothing. A `with` over the reader ends with it."""
        self._source.close()

    def read_all(self) -> pa.Table:
        """The rows not read yet, in memory. Raises `CdbError` when any of them could not be had."""
        with self._reading:
            if self._ended:
                return self.schema.empty_table()
            table = self._take(super().read_all)
            self._end()
            return table

    def read_next_batch(self) -> pa.RecordBatch:
        """The next batch. Raises `StopIteration` after the last, `CdbError` when it could not be had."""
        return self._next(super().read_next_batch)

    def read_next_batch_with_custom_metadata(self) -> pa.lib.RecordBatchWithMetadata:
        """As `read_next_batch`, with the metadata of the batch, of which the server sends none."""
        return self._next(super().read_next_batch_with_custom_metadata)

    def _end(self) -> None:
        self._take(self._source.require_end)
        self._ended = True
        self._source.close()

    def _export_to_c(self, out_ptr: int) -> None:
        self._passed_on()._export_to_c(out_ptr)

    def _next[T](self, read: Callable[[], T]) -> T:
        with self._reading:
            if self._ended:
                raise StopIteration
            try:
                return self._take(read)
            except StopIteration:
                self._end()
                raise

    def _passed_on(self) -> pa.RecordBatchReader:
        # for one that reads past this class: its batches come from `read_next_batch`, which closes the connection
        return pa.RecordBatchReader.from_batches(self.schema, self)

    def _take[T](self, read: Callable[[], T]) -> T:
        try:
            return read()
        except StopIteration:
            raise
        except (OSError, pa.ArrowInvalid) as error:
            self._source.close()
            raise _broken(error, self._source.timeout_seconds) from error
        except BaseException:
            self._source.close()
            raise


def connect(url: str, secret: str | None = None, *, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
            tls: ssl.SSLContext | None = None, symbol_dictionary: bool = False) -> Client:
    """A client of the server at `url`, such as `http://127.0.0.1:9000`; nothing is sent until the first query.

    `secret` is the content of one of the server's secret files, needed when the server asks for one.
    `timeout_seconds` is how long to wait for the server's next bytes. `tls` replaces the default checks of an `https`
    server's certificate, for one signed by an authority of your own. `symbol_dictionary` requests Arrow dictionary
    encoding for SYMBOL columns, which a server knows from 1.17.0 on. Raises `ValueError` for a URL that names no
    server, a secret that cannot be one, or a timeout that is not positive or is over 24 days.
    """
    # urlsplit drops tabs and line ends without a word
    if not url.isprintable() or " " in url:
        raise ValueError("the URL must hold no spaces or control characters")
    parts = urlsplit(url)
    if parts.scheme not in {"http", "https"} or not parts.hostname:
        raise ValueError("the URL must be http://host:port or https://host:port")
    if parts.path not in {"", "/"} or parts.query or parts.fragment or parts.username is not None:
        raise ValueError("the URL must hold a scheme, a host and a port only")
    host = _host(parts.hostname)
    port = parts.port
    if port == 0:
        raise ValueError("the port must be from 1 to 65535")
    if tls is not None and parts.scheme == "http":
        raise ValueError("tls needs an https URL")
    # the secret itself stays out of the message
    if secret is not None and (not secret or not secret.isascii() or not secret.isprintable() or " " in secret):
        raise ValueError("the secret must be printable ASCII without spaces or line ends")
    # not true of a NaN either
    if not 0 < timeout_seconds <= MAX_TIMEOUT_SECONDS:
        raise ValueError(f"the timeout must be positive and at most {MAX_TIMEOUT_SECONDS} seconds")
    if parts.scheme == "https":
        return Client(host, port or 443, tls or ssl.create_default_context(), secret, timeout_seconds,
                      symbol_dictionary=symbol_dictionary)
    return Client(host, port or 80, None, secret, timeout_seconds, symbol_dictionary=symbol_dictionary)


def _broken(error: Exception, timeout_seconds: float) -> CdbError:
    if isinstance(error, TimeoutError):
        return CdbError(f"the server sent nothing in time [timeoutSeconds={timeout_seconds:g}]")
    if isinstance(error, http.client.IncompleteRead):
        return _cut()
    if isinstance(error, pa.ArrowInvalid):
        return CdbError("the answer is not a whole Arrow stream", http.client.OK)
    return CdbError(f"the connection failed: {error or type(error).__name__}")


def _closed() -> CdbError:
    return CdbError("the reader is closed")


def _cut() -> CdbError:
    return CdbError("the answer ended before the query did; the server's log tells why", http.client.OK)


def _host(name: str) -> str:
    # the host as it is sent: an IP address, or a name in the letters DNS takes
    with contextlib.suppress(ValueError):
        return str(ipaddress.ip_address(name))
    try:
        host = name.encode("idna").decode("ascii")
    except UnicodeError as error:
        raise ValueError("the URL's host is not the name of one") from error
    if len(host) > MAX_HOST_LENGTH or not HOST.fullmatch(host):
        raise ValueError("the URL's host is not the name of one")
    return host


def _refusal(status: int, body: bytes) -> CdbError:
    try:
        answer = json.loads(body)
        position = answer["position"]
        return CdbError(answer["error"], status, position if position >= 0 else None)
    except (ValueError, KeyError, TypeError):
        # not cdb's: a proxy's page, or another server's
        return CdbError(f"the server answered with an error [status={status}]", status)
