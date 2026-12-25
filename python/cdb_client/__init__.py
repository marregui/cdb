"""A client that reads the query results of a cdb server as Arrow data: `connect`, `Client` and `CdbError`."""

from cdb_client.client import CdbError, Client, connect

__all__ = ("CdbError", "Client", "connect")
