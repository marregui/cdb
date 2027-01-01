package dev.marregui.cdb.server;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Both servers with a TLS identity from [Tls#load]: HTTPS answers a client that trusts the certificate and fails a
/// plain request; the PostgreSQL wire serves pgjdbc with `sslmode=verify-full`, refuses a startup without TLS with
/// `28000`, takes a cancel request, and refuses bytes sent after the SSL request before the handshake. The keystore
/// is a self-signed certificate for `127.0.0.1` made by the JDK's `keytool` in a temporary folder.
class TlsTest {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10L);
    private static final String PASSWORD = "cdb-test-password";
    // 2e11 rows: minutes of work, so only the cancel ends it in time
    private static final String LONG_QUERY = "select max(x) from long_sequence(200000000000)";
    // keytool makes one key pair in well under a second; a minute means it hung
    private static final long KEYTOOL_WAIT_SECONDS = 60;
    private static final int SSL_REQUEST = 80_877_103;

    @TempDir
    private static Path tlsDir;

    @TempDir
    private Path root;

    private static SSLContext serverTls;
    private static SSLContext clientTls;
    private static Path rootCert;

    private Cdb cdb;
    private CdbServer http;
    private PgServer pg;

    /// One keystore for the class, its password file beside it, and the certificate as PEM for the clients.
    @BeforeAll
    static void makeKeystore() throws Exception {
        final Path keystore = tlsDir.resolve(Tls.KEYSTORE);
        final String keytoolPath = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        final Process keytool = new ProcessBuilder(keytoolPath,
                "-genkeypair", "-alias", "cdb", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=127.0.0.1",
                "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-keystore",
                keystore.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD)
                .redirectErrorStream(true).redirectOutput(tlsDir.resolve("keytool.log").toFile()).start();
        assertThat(keytool.waitFor(KEYTOOL_WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(keytool.exitValue()).as(Files.readString(tlsDir.resolve("keytool.log"))).isZero();
        Files.writeString(tlsDir.resolve(Tls.PASSWORD), PASSWORD + '\n', StandardCharsets.UTF_8);
        serverTls = Tls.load(tlsDir);
        final KeyStore store = KeyStore.getInstance("PKCS12");
        try (final InputStream in = Files.newInputStream(keystore)) {
            store.load(in, PASSWORD.toCharArray());
        }
        final Certificate certificate = store.getCertificate("cdb");
        final KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("cdb", certificate);
        final TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, trust.getTrustManagers(), null);
        rootCert = tlsDir.resolve("root.pem");
        Files.writeString(rootCert, "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate.getEncoded())
                + "\n-----END CERTIFICATE-----\n", StandardCharsets.US_ASCII);
    }

    /// A fresh cdb per test with both servers on loopback, over TLS.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        http = CdbServer.start(cdb, loopback(), null, serverTls);
        pg = PgServer.start(cdb, loopback(), null, serverTls);
    }

    /// Closes both servers, then the cdb.
    @AfterEach
    void close() {
        try {
            pg.close();
        } finally {
            try {
                http.close();
            } finally {
                cdb.close();
            }
        }
    }

    /// No folder, or a folder without a keystore, serves plain; a keystore without its password, or with a wrong
    /// one, fails naming the file.
    @Test
    void theIdentityIsReadFromItsFolder(@TempDir final Path empty) throws IOException {
        assertThat(Tls.load(null)).isNull();
        assertThat(Tls.load(empty)).isNull();
        Files.copy(tlsDir.resolve(Tls.KEYSTORE), empty.resolve(Tls.KEYSTORE));
        assertThatThrownBy(() -> Tls.load(empty)).isInstanceOf(CdbException.class)
                .hasMessageContaining("without the keystore's password").hasMessageContaining(Tls.PASSWORD);
        Files.writeString(empty.resolve(Tls.PASSWORD), "wrong", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> Tls.load(empty)).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot open TLS keystore").hasMessageContaining(Tls.KEYSTORE);
    }

    /// The password is the file's text without its last line break, of either kind, or none; a file the server may not
    /// read fails naming it.
    @Test
    void thePasswordIsTheFilesTextWithoutItsLineBreak(@TempDir final Path folder) throws IOException {
        Files.copy(tlsDir.resolve(Tls.KEYSTORE), folder.resolve(Tls.KEYSTORE));
        final Path password = folder.resolve(Tls.PASSWORD);
        for (final String text : List.of(PASSWORD, PASSWORD + '\n', PASSWORD + "\r\n")) {
            Files.writeString(password, text, StandardCharsets.UTF_8);
            assertThat(Tls.load(folder)).isNotNull();
        }
        for (final String text : List.of("", "\n", PASSWORD + "\n\n")) {
            Files.writeString(password, text, StandardCharsets.UTF_8);
            assertThatThrownBy(() -> Tls.load(folder)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot open TLS keystore");
        }
        Files.setPosixFilePermissions(password, PosixFilePermissions.fromString("---------"));
        assertThatThrownBy(() -> Tls.load(folder)).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read the keystore's password").hasMessageContaining(password.toString());
    }

    /// A keystore that holds only a certificate has nothing to prove the server with: the start fails, rather than
    /// each client's handshake.
    @Test
    void aKeystoreWithoutAPrivateKeyIsRefused(@TempDir final Path folder) throws Exception {
        final KeyStore store = KeyStore.getInstance("PKCS12");
        try (final InputStream in = Files.newInputStream(tlsDir.resolve(Tls.KEYSTORE))) {
            store.load(in, PASSWORD.toCharArray());
        }
        final KeyStore certificates = KeyStore.getInstance("PKCS12");
        certificates.load(null, null);
        certificates.setCertificateEntry("cdb", store.getCertificate(store.aliases().nextElement()));
        try (final OutputStream out = Files.newOutputStream(folder.resolve(Tls.KEYSTORE))) {
            certificates.store(out, PASSWORD.toCharArray());
        }
        Files.writeString(folder.resolve(Tls.PASSWORD), PASSWORD, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> Tls.load(folder)).isInstanceOf(CdbException.class)
                .hasMessageContaining("without a private key").hasMessageContaining(Tls.KEYSTORE);
    }

    /// HTTPS answers a query from a client that trusts the certificate; a plain HTTP request to the port fails.
    @Test
    void httpIsServedOverTlsOnly() throws Exception {
        final String query = "/exec?query=select%201%20x%20from%20long_sequence(1)";
        try (final HttpClient client = HttpClient.newBuilder().sslContext(clientTls).build()) {
            final HttpResponse<String> answer = client.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + http.port() + query))
                            .timeout(REQUEST_TIMEOUT).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(answer.body()).contains("\"dataset\":[[1]]");
        }
        try (final HttpClient plain = HttpClient.newHttpClient()) {
            assertThatThrownBy(() -> plain.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.port() + query))
                            .timeout(REQUEST_TIMEOUT).build(),
                    HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
        }
    }

    /// pgjdbc verifies the certificate and the address (`verify-full`) and runs statements in both query modes.
    @Test
    void pgjdbcConnectsOverVerifiedTls() throws SQLException {
        for (final String mode : List.of("", "&preferQueryMode=simple")) {
            try (final Connection connection = connect("verify-full" + mode);
                 final Statement statement = connection.createStatement()) {
                statement.execute("create table if not exists t (ts TIMESTAMP, n LONG) timestamp(ts) partition by DAY");
                statement.execute("insert into t values ('2026-12-21T10:00:00.000000Z', 1)");
                try (final ResultSet rows = statement.executeQuery("select count() from t")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isPositive();
                }
            }
        }
    }

    /// A startup that did not ask for TLS is refused with `invalid_authorization_specification` (28000).
    @Test
    void aStartupWithoutTlsIsRefused() {
        assertThatThrownBy(() -> connect("disable").close()).isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("28000"))
                .hasMessageContaining("refuse connection without TLS");
    }

    /// pgjdbc's query timeout sends a cancel request on a connection of its own; the server takes it and the
    /// statement ends with `query_canceled` (57014).
    @Test
    void aCancelRequestReachesASessionOverTls() throws SQLException {
        try (final Connection connection = connect("verify-full");
             final Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(1);
            assertThatThrownBy(() -> statement.executeQuery(LONG_QUERY).close()).isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("57014"));
        }
    }

    /// Bytes sent after the SSL request, before the server's answer, would be read as if they came over TLS: the
    /// server answers an error instead of `S`, and closes the connection.
    @Test
    void bytesAfterTheSslRequestAreRefused() throws IOException {
        try (final Socket socket = new Socket(InetAddress.getLoopbackAddress(), pg.port())) {
            socket.setSoTimeout(5_000);
            final OutputStream out = socket.getOutputStream();
            final byte[] junk = "junk".getBytes(StandardCharsets.US_ASCII);
            out.write(ByteBuffer.allocate(12).putInt(8).putInt(SSL_REQUEST).put(junk).array());
            out.flush();
            final DataInputStream in = new DataInputStream(socket.getInputStream());
            assertThat(in.read()).isEqualTo('E');
            final byte[] body = new byte[in.readInt() - 4];
            in.readFully(body);
            assertThat(new String(body, StandardCharsets.UTF_8)).contains("refuse data after SSL request");
            assertThat(in.read()).isEqualTo(-1);
        }
    }

    /// A request for TLS on a session that has it already is answered `N`, as on a server without a certificate: TLS
    /// is not laid over TLS.
    @Test
    void aSecondSslRequestIsAnsweredNo() throws IOException {
        final byte[] request = ByteBuffer.allocate(8).putInt(8).putInt(SSL_REQUEST).array();
        try (final Socket socket = new Socket(InetAddress.getLoopbackAddress(), pg.port())) {
            socket.setSoTimeout(4_000);
            socket.getOutputStream().write(request);
            assertThat(socket.getInputStream().read()).isEqualTo('S');
            try (final Socket secured = clientTls.getSocketFactory()
                    .createSocket(socket, "127.0.0.1", pg.port(), false)) {
                secured.getOutputStream().write(request);
                secured.getOutputStream().flush();
                assertThat(secured.getInputStream().read()).isEqualTo('N');
            }
        }
    }

    private Connection connect(final String sslmode) throws SQLException {
        final Properties properties = new Properties();
        properties.setProperty("user", "admin");
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "30");
        properties.setProperty("password", "quest");
        // the client's own key and certificate files default to the user's home: point them into the test's folder
        properties.setProperty("sslcert", tlsDir.resolve("absent.crt").toString());
        properties.setProperty("sslkey", tlsDir.resolve("absent.key").toString());
        properties.setProperty("sslrootcert", rootCert.toString());
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pg.port() + "/qdb?sslmode=" + sslmode,
                properties);
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }
}
