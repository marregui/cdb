package dev.marregui.cdb.server;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.server.wire.Rows;

import static org.assertj.core.api.Assertions.assertThat;

/// The JDK's HTTP server sends without waiting (TCP_NODELAY) once a server of this module has started, also one a
/// program embeds. The JDK reads the setting once per JVM, so each case starts a JVM of its own and asks the JDK what
/// it read.
class HttpNoDelayTest {

    private static final String PROPERTY = "sun.net.httpserver.nodelay";

    @TempDir
    Path folder;

    /// With nothing set, starting a server turns TCP_NODELAY on.
    @Test
    void startingAServerTurnsNoDelayOn() throws IOException, InterruptedException {
        assertThat(noDelayInAFreshJvm()).isEqualTo("true");
    }

    /// An operator's own value stays.
    @Test
    void aValueGivenStays() throws IOException, InterruptedException {
        assertThat(noDelayInAFreshJvm("-D" + PROPERTY + "=false")).isEqualTo("false");
    }

    /// The child: starts a server and prints what the JDK's HTTP server read of the setting.
    public static void main(final String[] args) throws ReflectiveOperationException {
        try (final CdbServer _ = CdbServer.start(new CdbServer.Backend() {

            @Override
            public Rows run(final String sql, final int maxRows, final Long maxLagMillis) {
                throw new UnsupportedOperationException("refuse queries [backend=no delay]");
            }

            @Override
            public CdbAppender appender() {
                throw new UnsupportedOperationException("refuse writes [backend=no delay]");
            }
        }, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
            final Method noDelay = Class.forName("sun.net.httpserver.ServerConfig").getDeclaredMethod("noDelay");
            noDelay.setAccessible(true);
            System.out.println(noDelay.invoke(null));
        }
    }

    private String noDelayInAFreshJvm(final String... options) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-opens", "jdk.httpserver/sun.net.httpserver=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path")));
        command.addAll(List.of(options));
        command.add(HttpNoDelayTest.class.getName());
        final Path printed = folder.resolve("printed");
        final Process child = new ProcessBuilder(command).redirectOutput(printed.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertThat(child.waitFor(60L, TimeUnit.SECONDS)).isTrue();
            return Files.readString(printed).strip();
        } finally {
            child.destroyForcibly();
        }
    }
}
