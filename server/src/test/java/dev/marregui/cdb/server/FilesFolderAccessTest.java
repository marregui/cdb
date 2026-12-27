package dev.marregui.cdb.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbServe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The files folder over HTTP: neither secret reads a file outside it, and the folder of the secrets is refused as the
/// files folder.
class FilesFolderAccessTest {

    @TempDir
    private Path dir;

    /// With the owner's secret and with the read-only one, each way out of the folder is refused and a link inside it
    /// reads.
    @Test
    void neitherSecretReadsOutsideTheFolder() throws IOException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        final Path auth = dir.resolve("auth");
        Files.writeString(dir.resolve("x"), "s\nhidden\n");
        Files.writeString(files.resolve("in.csv"), "s\ninside\n");
        Files.createSymbolicLink(files.resolve("inner.csv"), Path.of("in.csv"));
        final Path globbed = Files.createDirectory(files.resolve("globbed"));
        Files.writeString(globbed.resolve("a.csv"), "s\ninside\n");
        Files.createSymbolicLink(globbed.resolve("b.csv"), dir.resolve("x"));
        Files.createSymbolicLink(files.resolve("out.csv"), dir.resolve("x"));
        final Secrets secrets = Secrets.load(auth);
        try (final Cdb cdb = CdbServe.open(options("--files-dir", files.toString(), "--auth-dir", auth.toString()));
                final CdbServer server =
                        CdbServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                        secrets)) {
            for (final String name : List.of(Secrets.OWNER_FILE, Secrets.READ_ONLY_FILE)) {
                final String secret = Files.readString(auth.resolve(name), StandardCharsets.US_ASCII).strip();
                for (final String function : List.of("read_csv", "read_parquet")) {
                    for (final String path : List.of("../x", "/etc/passwd", "out.csv", "globbed/*.csv")) {
                        final CdbServerAccessTest.Answer refused = exec(server, secret, function, path);
                        assertThat(refused.status()).as("%s %s %s", name, function, path).isEqualTo(400);
                        assertThat(refused.body()).contains("refuse path outside the files folder")
                                .doesNotContain("hidden");
                    }
                }
                final CdbServerAccessTest.Answer read = exec(server, secret, "read_csv", "inner.csv");
                assertThat(read.status()).as(name).isEqualTo(200);
                assertThat(read.body()).contains("inside");
            }
        }
    }

    /// The option names the folder; one that holds, is or sits in the folder of the secrets or of the TLS identity is
    /// refused before anything opens, also when that folder is yet to be made.
    @Test
    void theFolderIsApartFromTheSecrets() throws IOException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        assertThat(options("--files-dir", files.toString()).filesDir()).isEqualTo(files);
        assertThat(options().filesDir()).isNull();
        final Path link = Files.createSymbolicLink(dir.resolve("link"), files);
        // after a link, `..` is the parent of its target: this one is the files folder's `auth`
        Files.createSymbolicLink(dir.resolve("below"), Files.createDirectory(files.resolve("sub")));
        final Path stepped = Path.of(dir + "/below/../auth");
        for (final String option : List.of("--auth-dir", "--tls-dir")) {
            for (final Path secret : List.of(files, files.resolve("new"), dir, link, link.resolve("a").resolve("b"),
                    stepped)) {
                assertThatThrownBy(() -> CdbServe.open(options("--files-dir", files.toString(), option,
                        secret.toString()))).as("%s %s", option, secret).isInstanceOf(CdbException.class)
                        .hasMessageContaining("shares files with a secret folder");
            }
        }
        assertThat(dir.resolve("root")).doesNotExist();
    }

    /// Describing a pattern of 2,000 files over the wire ends at the statement's deadline, 1 ms here, as running it
    /// does.
    @Test
    void theDeadlineEndsADescribeOfManyFiles() throws IOException, SQLException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        for (int i = 0; i < 2_000; i++) {
            Files.writeString(files.resolve(i + ".csv"), "s\n");
        }
        try (final Cdb cdb = CdbServe.open(options("--files-dir", files.toString()));
                final PgServer server =
                        PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                        3_000, 10_000, 1L, 10);
                final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                        + "/cdb?user=u");
                final PreparedStatement query = connection.prepareStatement("SELECT * FROM read_csv('*.csv')")) {
            for (final Executable run : List.<Executable>of(query::getMetaData, query::executeQuery)) {
                assertThatThrownBy(run::execute).isInstanceOfSatisfying(SQLException.class,
                        cancelled -> {
                            assertThat(cancelled.getSQLState()).isEqualTo("57014");
                            assertThat(cancelled.getMessage()).contains("deadlineMillis=1,");
                        });
            }
        }
    }

    private static CdbServerAccessTest.Answer exec(
            final CdbServer server,
            final String secret,
            final String function,
            final String path
    ) throws IOException {
        return CdbServerAccessTest.Raw.exec(server.port(), "127.0.0.1:" + server.port(),
                "SELECT * FROM " + function + "('" + path + "')", Map.of("Authorization", "Bearer " + secret));
    }

    private CdbServe.Options options(final String... more) {
        final String[] args = new String[more.length + 2];
        args[0] = dir.resolve("root").toString();
        args[1] = "0";
        System.arraycopy(more, 0, args, 2, more.length);
        return CdbServe.parse(args);
    }
}
