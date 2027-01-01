# The Python package `cdb_client`

![A Client opens one connection for each query; the reader it returns is a pyarrow reader over the body of the answer](../images/pkg-python-client-map.svg)

**In one paragraph.** This package runs a query on a cdb server from Python and gives its rows as Arrow data, batch by
batch or as one table. It is one file of about three hundred lines in `python/cdb_client`. It sends the query to the
server's `/arrow` endpoint with Python's own `http.client`, and `pyarrow` decodes the answer. Programs and notebooks
call it. Its main care is the end of an answer: rows that are missing always raise an error.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| checks the address, the secret and the timeout | checking the server's certificate: Python's `ssl` |
| sends one query and turns a refusal into a `CdbError` | running the query, and its limits: the server |
| hands the rows on as they arrive | decoding Arrow, and converting to pandas and others: `pyarrow` |
| tells a complete answer from one that was cut | writing rows: the server's `/write` and `/ingest` endpoints |
| closes the connection as soon as nobody needs it | stopping the query: the server sees the closed connection |

> **Learn: a zero-copy format.** Most formats make the reader build its own objects from what arrives. An Arrow batch
> already has the layout that the columns have in memory. `pyarrow` reads its description and then points at the bytes
> it received. The numbers of a batch therefore cost one read, and not one Python object each.

## 2. How it works

### 2.1 Connecting

`connect` sends nothing. It checks the URL and returns a `Client`, a frozen dataclass of the host, the port, the TLS
settings, the secret, the timeout and whether to ask for dictionaries (`symbol_dictionary`, sent in each query's URL).
The checks are strict where Python's libraries are lenient: a control character in
the URL, a path, a user name, port 0, or a secret with a space raise a `ValueError` before any query. The secret is not
in the message, and not in the `repr` of the client.

A `Client` holds no connection. Each query opens its own, so several threads can share one client without a lock.

### 2.2 One query

`Client.reader(sql)` does the work, and `Client.table(sql)` is `reader` and then `read_all`.

1. It connects and keeps the socket in `peer`. `http.client` lets go of its own reference when an answer is the last on
   its connection, and `close` needs the socket later.
2. `_ask` posts `{"sql": …}` to `/arrow`, with the secret as a `Bearer` token.
3. A status other than 200 goes to `_refusal`. It takes the message and the position out of the server's JSON. When the
   body is not cdb's, for example a proxy's error page, the message holds the status only.
4. An answer that is not an Arrow stream is refused, and so is one without HTTP chunks (see 2.3).
5. `_Source` wraps the body as a file, and `_Reader` reads Arrow from that file.

`_Reader` is a subclass of pyarrow's stream reader. Whatever takes a pyarrow reader takes it too. It adds what
pyarrow has no reason to do: closing the connection, raising `CdbError`, and checking the end.

### 2.3 Knowing that the answer is whole

![Where an answer may stop, what the client has at that point, and why each stop but the last raises CdbError](../images/pkg-python-client-end.svg)

The status 200 arrives before the first row. When the query fails later, the server can only close the connection. The
client must notice, and pyarrow alone does not: it takes a body that ends between two batches for a complete one.

So there are three checks.

- `_Source.read` raises when it gets fewer bytes than pyarrow asked for. pyarrow never asks for more than a whole stream
  has.
- `_Source.require_end` runs after pyarrow has seen the end of the rows. It reads one byte more. The body must be over,
  which `http.client` says only after the last HTTP chunk.
- `_ask` refuses an answer without chunks. A proxy that takes them off also takes away the mark that says "this is all".

The first two raise the same message, that the answer ended before the query did. The server's log has the reason.

### 2.4 Closing

A reader closes its connection at the end of its rows, at any failure, at the end of a `with`, on `close`, and when
Python drops it. The server notices when it next has a batch to send, and ends the query.

`close` may come from another thread while the first waits for the server. Closing a response under a thread that reads
it is not safe in Python. So `_Source.close` first shuts the socket down, which wakes the reading thread with an error
or an end. Then it takes the lock that the reading thread held, and closes the response. The reading thread finds
`closed` set and raises "the reader is closed".

`cast` and the C interface of Arrow return readers that would bypass the methods of `_Reader`. `_passed_on` puts a plain
pyarrow reader in between that takes its batches from `read_next_batch`, so all checks still run.

### 2.5 Threads and what must stay true

The package starts no threads.

| State | Guarded by |
|---|---|
| reading from the stream, `_ended` | `_Reader._reading`: pyarrow's reader is made for one thread at a time |
| reading from and closing the response | `_Source._reading` |
| `_Source.closed` | written without a lock, before the shutdown that wakes the reader, and read again after each read |
| `Client` | nothing: it never changes |

- **Every failure is a `CdbError`.** Socket, HTTP and Arrow errors are turned into one in `_broken`. Only a wrong
  argument to `connect` is a `ValueError`.
- **Missing rows never pass for a result.** Every new way to read must go through `_take` and end in `_end`.
- **The timeout is longer than the server's.** The server gives up a query after 60 seconds without a batch, and the
  client waits for 90, so the client gets the server's message and not only a timeout of its own.
- **`pyarrow` is the only dependency.** The rest comes with Python.

## 3. The files and classes

| File or class | Role |
|---|---|
| `__init__.py` | The public names: `connect`, `Client`, `CdbError`. |
| `client.py` | All of the code. |
| `client.connect` | Checks the address, the secret and the timeout, and makes a `Client`. |
| `client.Client` | A server and how to reach it. `reader` and `table` run a query. |
| `client.CdbError` | What went wrong: the message, the HTTP status, and the position in the statement. |
| `client._Source` | The body of an answer as a file: refuses a short read, and closes the connection from any thread. |
| `client._Reader` | pyarrow's stream reader, with the check of the end and the closing. |

## 4. Where to change what

The tests are in `python/tests`. `conftest.py` starts a real server from cdb's jar, so nothing is simulated except the
broken servers that a test writes itself.

| To do this | Start here | The tests that hold it |
|---|---|---|
| accept another form of address | `connect`, `_host` | `test_refuses_an_address_or_a_secret_that_cannot_be_one` |
| send a parameter with the query | `Client._ask`, and `QueryBody` in the server | `test_reads_batch_by_batch`, `test_an_error_has_the_servers_message_status_and_position` |
| add a way to read | `_Reader`, through `_next` or `_take` | `test_an_answer_cut_anywhere_raises`, `test_threads_share_a_reader` |
| change how a reader closes | `_Source.close` | `test_a_reader_closed_by_another_thread_raises`, `test_a_reader_left_early_ends_its_query` |
| support a new column type | `ArrowWriter` in the server: the client has no code for types | `test_types.py` compares random tables with the JSON answer |

## Where next

- [cdb from Python](../python.md): how to install and use the client, its types and its errors.
- [`server.wire`](server-wire.md#23-rows-out-as-arrow): the bytes that the client reads.
- [`server`](server.md): the endpoint that answers, and what it does when a client leaves.
- [ADR 0028](../adr/0028-cdb-arrow-stream.md): why the client has this shape.
