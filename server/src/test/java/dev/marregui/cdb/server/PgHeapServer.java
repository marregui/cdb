package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;

import dev.marregui.cdb.Cdb;

/// A PostgreSQL server on the store of a folder, for a test that gives it a JVM of its own: prints its port, and serves
/// until its input ends, which it does when the parent closes it or dies.
final class PgHeapServer {

    private PgHeapServer() {
    }

    /// `args` is the folder of the store.
    public static void main(final String[] args) throws IOException {
        try (final Cdb cdb = Cdb.open(Path.of(args[0]));
             final PgServer server = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
            System.out.println(server.port());
            System.in.transferTo(System.out);
        }
    }
}
