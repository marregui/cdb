package dev.marregui.cdb;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.server.ChildJvm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The launcher's command line: what it reads, what it refuses before a store is opened, and a process that serves
/// with every option, ends at a stop signal and leaves a store that opens again.
class CdbServeTest {

    /// A JVM starts in well under a second; the rest bounds one that hangs on a loaded machine.
    private static final long CHILD_SECONDS = 30;
    /// The JVM's exit status after the signal a service manager stops it with: 128 and its number.
    private static final int STOPPED = 128 + 15;

    @TempDir
    private Path root;

    /// A size is bytes, or a number of a unit, each 1024 of the one before, in either case.
    @ParameterizedTest
    @CsvSource({"1,1", "1000,1000", "2k,2048", "3M,3145728", "1g,1073741824", "1T,1099511627776",
            "9223372036854775807,9223372036854775807"})
    void readsASize(final String text, final long bytes) {
        final CdbServe.Options options = CdbServe.parse(
                new String[] {"db", "0", "--storage-limit", text, "--query-memory", text});
        assertThat(options.storageLimitBytes()).isEqualTo(bytes);
        assertThat(options.queryMemoryBytes()).isEqualTo(bytes);
    }

    /// A size that is not a number, not positive or over a long is refused, naming its option.
    @ParameterizedTest
    @ValueSource(strings = {"", "k", "many", "1.5G", "0", "-1", "0M", "9007199254740992K", "8388608T",
            "9223372036854775808"})
    void refusesASizeItCannotUse(final String text) {
        assertThatThrownBy(() -> CdbServe.parse(new String[] {"db", "0", "--storage-limit", text}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("[option=--storage-limit, value=" + text + ']');
    }

    /// A count or an interval below 0 is refused, naming it.
    @ParameterizedTest
    @CsvSource({"--query-threads,option=--query-threads", "--log-force-ms,option=--log-force-ms",
            "--read-max-lag-ms,millis=-1"})
    void refusesANegativeValue(final String option, final String named) {
        assertThatThrownBy(() -> CdbServe.parse(new String[] {"db", "0", option, "-1"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(named);
    }

    /// An option at the end without its value, and anything but two arguments beside the options, is refused with the
    /// usage.
    @Test
    void refusesACommandLineThatIsNotWhole() {
        assertThatThrownBy(() -> CdbServe.parse(new String[] {"db", "0", "--bind"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("missing option value [option=--bind, usage=");
        assertThatThrownBy(() -> CdbServe.main(new String[0])).isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("expected two arguments [usage=");
        for (final String[] args : List.of(new String[0], new String[] {"db"}, new String[] {"db", "0", "--what"})) {
            assertThatThrownBy(() -> CdbServe.parse(args)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("expected two arguments [usage=");
        }
        assertThatThrownBy(() -> CdbServe.main(new String[] {"--restore", "backup"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("expected a backup and a data root [usage=--restore <backup> <root>]");
    }

    /// A store opened with a setting it refuses is closed again: the same root opens with a good one.
    @Test
    void aRefusedSettingLeavesTheStoreClosed() {
        final Path db = root.resolve("db");
        assertThatThrownBy(() -> CdbServe.open(new CdbServe.Options(db, 0, -1, null, -1L, -1, 0L, null)))
                .isInstanceOf(RuntimeException.class);
        try (final Cdb cdb = CdbServe.open(new CdbServe.Options(db, 0, -1, null, 0L, -1, 0L, null))) {
            assertThat(cdb.tables()).isEmpty();
        }
    }

    /// A process with every option serves on both doors, says so in one line, and at a stop signal closes what it
    /// serves before its log: the last lines are in it, and the store opens again.
    @Test
    void aProcessServesWithEveryOptionAndStopsAtASignal() throws Exception {
        final Path db = root.resolve("db");
        final Path log = root.resolve("serve.log");
        final Process serving = ChildJvm.serve(db.toString(), "0", "--pg-port", "0", "--bind", "127.0.0.1",
                        "--read-max-lag-ms", "1000", "--query-threads", "1", "--log-force-ms", "1", "--auth-dir",
                        root.resolve("auth").toString(), "--storage-limit", "1G", "--query-memory", "64M",
                        "--files-dir", Files.createDirectory(root.resolve("files")).toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            awaitServing(serving, log);
            assertThat(Files.readString(log)).contains("address=127.0.0.1, port=", ", pgPort=",
                    ", auth=true, tls=false]");
            serving.destroy();
            assertThat(serving.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(serving.exitValue()).isEqualTo(STOPPED);
        } finally {
            serving.destroyForcibly();
        }
        assertThat(Files.readString(log)).contains("stopped serving cdb over pg wire [port=",
                "stopped serving cdb [port=");
        try (final Cdb cdb = Cdb.open(db)) {
            assertThat(cdb.tables()).isEmpty();
        }
    }

    /// A JVM started with a log manager of its own keeps it, and without `--pg-port` only the HTTP door is named.
    @Test
    void aProcessWithItsOwnLogManagerServesHttpAlone() throws Exception {
        final Path log = root.resolve("serve.log");
        final ProcessBuilder launcher = ChildJvm.serve(root.resolve("db").toString(), "0");
        launcher.command().add(1, "-Djava.util.logging.manager=java.util.logging.LogManager");
        final Process serving = launcher.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            awaitServing(serving, log);
            assertThat(Files.readString(log)).contains("cdb serving [root=", ", auth=false, tls=false]")
                    .doesNotContain("pgPort");
            serving.destroy();
            assertThat(serving.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(serving.exitValue()).isEqualTo(STOPPED);
        } finally {
            serving.destroyForcibly();
        }
    }

    /// With a secret folder an address other machines reach is not refused: the launcher goes on to bind it. The
    /// address here is a documentation one no interface has, so that no port is opened.
    @Test
    void aNonLoopbackAddressWithSecretsIsNotRefused() throws Exception {
        final List<String> output = failed(ChildJvm.serve(root.resolve("db").toString(), "0", "--bind",
                "192.0.2.1", "--auth-dir", root.resolve("auth").toString()));
        assertThat(output).anySatisfy(line -> assertThat(line).contains("could not serve cdb [address="))
                .noneSatisfy(line -> assertThat(line).startsWith("refuse to bind"));
    }

    /// A process whose port is taken ends by itself with a failure that names the address.
    @Test
    void aProcessWhosePortIsTakenFails() throws Exception {
        final List<String> output = new ArrayList<>();
        try (final ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            output.addAll(failed(ChildJvm.serve(root.resolve("db").toString(),
                    Integer.toString(taken.getLocalPort()))));
            assertThat(output).anySatisfy(line -> assertThat(line).contains("could not serve cdb [address=")
                    .contains(":" + taken.getLocalPort() + ']'));
        }
        assertThat(output).noneSatisfy(line -> assertThat(line).startsWith("cdb serving"));
    }

    private static void awaitServing(final Process serving, final Path log) throws IOException {
        final long startNanos = System.nanoTime();
        while (!Files.readString(log).contains("cdb serving [root=")) {
            assertThat(serving.isAlive()).as(Files.readString(log)).isTrue();
            assertThat(System.nanoTime() - startNanos).isLessThan(TimeUnit.SECONDS.toNanos(CHILD_SECONDS));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    private List<String> failed(final ProcessBuilder launcher) throws IOException, InterruptedException {
        final Path log = root.resolve("failed.log");
        final Process process = launcher.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(CHILD_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(1);
            return Files.readAllLines(log);
        } finally {
            process.destroyForcibly();
        }
    }
}
