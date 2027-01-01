package dev.marregui.cdb.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the PostgreSQL wire refuses, by the code it answers with: startup packets, passwords and messages no driver
/// sends. Each test writes a whole conversation on a socket of its own and reads the server's side to its end.
class PgRefusalsTest {

    private static final String OWNER = "0123456789abcdef".repeat(4);
    private static final String READ_ONLY = "fedcba9876543210".repeat(4);
    private static final int PROTOCOL_3 = 196_608;
    private static final int PROTOCOL_2 = 131_072;
    /// Terminate: the server closes the connection, which ends the conversation.
    private static final byte[] END = message('X');
    private static final byte[] SYNC = message('S');
    /// PostgreSQL's code of a cancel request, in the place of a protocol's version.
    private static final int CANCEL_REQUEST = 80_877_102;
    /// PostgreSQL's codes of the offers to secure a connection, sent where a version would be.
    private static final int SSL_REQUEST = 80_877_103;
    private static final int GSSENC_REQUEST = 80_877_104;

    @TempDir
    private Path root;

    @TempDir
    private Path auth;

    private Cdb cdb;
    private PgServer server;

    /// A fresh cdb per test, served without secrets.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        server = PgServer.start(cdb, loopback());
    }

    /// Closes the server, then the cdb.
    @AfterEach
    void close() {
        server.close();
        cdb.close();
    }

    /// A startup packet shorter than its own header or longer than the limit, and one of another protocol, end the
    /// connection with a protocol violation.
    @Test
    void aStartupPacketItCannotReadIsAProtocolViolation() throws IOException {
        assertThat(conversation(bytes(out -> out.writeInt(4)))).containsExactly("E 08P01");
        assertThat(conversation(bytes(out -> out.writeInt(Integer.MAX_VALUE)))).containsExactly("E 08P01");
        assertThat(conversation(startup(PROTOCOL_2))).containsExactly("E 08P01");
    }

    /// A message whose length is below its own four bytes or over the limit ends the session, as where the next one
    /// starts is unknown.
    @Test
    void aMessageLengthOutOfRangeEndsTheSession() throws IOException {
        for (final int length : new int[] {3, -1, Integer.MAX_VALUE}) {
            assertThat(session(bytes(out -> {
                out.writeByte('Q');
                out.writeInt(length);
            }))).as("length " + length).containsExactly("E 08P01");
        }
    }

    /// A message shorter than what it announces is refused, and so is the rest up to the next Sync; the session then
    /// goes on.
    @Test
    void aTruncatedMessageIsRefusedAndTheSessionGoesOn() throws IOException {
        final byte[] bind = message('B', out -> {
            text(out, "");
            text(out, "one");
            out.writeShort(0);
            out.writeShort(1);
            // null is -1: nothing else is below 0
            out.writeInt(-2);
        });
        assertThat(session(parse("one", "select $1"), bind, SYNC, query("select 1"), END))
                .containsExactly("1", "E 08P01", "Z", "T", "D", "C", "Z");
    }

    /// A name no statement or portal has, a type no message has, and a text that is not terminated are refused; a
    /// password nobody asked for is passed over.
    @Test
    void whatTheSessionDoesNotKnowIsRefusedAndTheSessionGoesOn() throws IOException {
        assertThat(session(describe('S', "none"), SYNC, describe('P', "none"), SYNC, message('!'),
                message('p', out -> text(out, "again")), query("select 1"), END))
                .containsExactly("E 26000", "Z", "E 34000", "Z", "E 42000", "Z", "T", "D", "C", "Z");
    }

    /// A Flush sends what was answered so far without a Sync: a client that waits for it gets its answer.
    @Test
    void aFlushSendsTheAnswersSoFar() throws IOException {
        try (final Socket socket = CdbServerAccessTest.Raw.open(server.port())) {
            socket.getOutputStream().write(startup(PROTOCOL_3));
            final DataInputStream in = new DataInputStream(socket.getInputStream());
            while (in.readByte() != 'Z') {
                in.readNBytes(in.readInt() - 4);
            }
            in.readNBytes(in.readInt() - 4);

            socket.getOutputStream().write(parse("one", "select 1"));
            socket.getOutputStream().write(message('H'));
            assertThat((char) in.readByte()).isEqualTo('1');
        }
    }

    /// A session keeps at most 1024 named statements: one more is refused, a name it has may be used again, and one it
    /// closes makes room.
    @Test
    void namedStatementsAreBounded() throws IOException {
        final byte[] full = bytes(out -> {
            for (int i = 0; i < PgSession.MAX_PREPARED; i++) {
                out.write(parse("s" + i, "select 1"));
            }
        });
        final List<String> answers = session(full, SYNC, parse("more", "select 1"), SYNC,
                message('C', out -> {
                    out.writeByte('S');
                    text(out, "s0");
                }), parse("more", "select 1"), SYNC, END);
        assertThat(answers.subList(0, PgSession.MAX_PREPARED)).containsOnly("1");
        assertThat(answers.subList(PgSession.MAX_PREPARED, answers.size()))
                .containsExactly("Z", "E 42000", "Z", "3", "1", "Z");
    }

    /// A statement is described before its parameters have values: one that takes no null there is described as with a
    /// number, and one no value makes right is refused.
    @Test
    void aStatementIsDescribedWithoutItsValues() throws IOException {
        cdb.run("create table t (ts timestamp, n long) timestamp(ts) partition by day");
        assertThat(session(parse("limited", "select n from t limit $1"), describe('S', "limited"), SYNC, END))
                .containsExactly("1", "t", "T", "Z");
        assertThat(session(parse("wrong", "select absent from t limit $1"), describe('S', "wrong"), SYNC, END))
                .endsWith("E 42000", "Z");
        // a step takes no null, which only the second guess, a number, gets past
        assertThat(session(parse("step", "select timestamp_sequence(0, $1) as ts from long_sequence(1)"),
                describe('S', "step"), SYNC, END)).containsExactly("1", "t", "T", "Z");
        // a null the client wrote itself stands for no parameter
        assertThat(session(parse("own", "select n from t where n = (null) or n = $1"), describe('S', "own"), SYNC,
                END)).containsExactly("1", "t", "T", "Z");
    }

    /// A statement the session answers itself is described by its one column, or as answering no row.
    @Test
    void aStatementTheSessionAnswersIsDescribed() throws IOException {
        assertThat(session(parse("level", "show transaction isolation level"), describe('S', "level"),
                parse("start", "begin"), describe('S', "start"), SYNC, END))
                .containsExactly("1", "t", "T", "1", "t", "n", "Z");
    }

    /// A portal whose rows are partly fetched is described, and then fetched to its end.
    @Test
    void aPortalPartlyFetchedIsStillDescribed() throws IOException {
        assertThat(session(parse("three", "select x from long_sequence(3)"), bind("p", "three"), execute("p", 1),
                describe('P', "p"), execute("p", 0), SYNC, END))
                .containsExactly("1", "2", "D", "s", "T", "D", "D", "C", "Z");
    }

    /// Result formats for fewer columns than there are, but more than one, leave the other columns as text.
    @Test
    void columnsPastTheLastResultFormatAreText() throws IOException {
        assertThat(session(parse("wide", "select 1, 2, 3"), bind("p", "wide", 0, 0), describe('P', "p"),
                execute("p", 0), SYNC, END)).containsExactly("1", "2", "T", "D", "C", "Z");
    }

    /// A null in the binary format for a parameter without a type is a null.
    @Test
    void aBinaryNullWithoutATypeIsANull() throws IOException {
        final byte[] bound = message('B', out -> {
            text(out, "");
            text(out, "one");
            out.writeShort(1);
            out.writeShort(1);
            out.writeShort(1);
            out.writeInt(-1);
            out.writeShort(0);
        });
        assertThat(session(parse("one", "select $1"), bound, execute("", 0), SYNC, END))
                .containsExactly("1", "2", "D", "C", "Z");
    }

    /// `DEALLOCATE` without a name is answered and closes no statement.
    @Test
    void aDeallocateWithoutANameClosesNothing() throws IOException {
        assertThat(session(parse("kept", "select 1"), SYNC, query("deallocate"), describe('S', "kept"), SYNC, END))
                .containsExactly("1", "Z", "C", "Z", "t", "T", "Z");
    }

    /// A startup whose parameters end without their closing zero byte starts a session; a cancel request too short
    /// to name a session is closed without an answer, and the server serves on.
    @Test
    void anOddStartupPacketIsTakenAsFarAsItGoes() throws IOException {
        assertThat(conversation(bytes(out -> {
            out.writeInt(19);
            out.writeInt(PROTOCOL_3);
            text(out, "user");
            text(out, "admin");
        }), END)).startsWith("R").endsWith("Z");
        assertThat(conversation(bytes(out -> {
            out.writeInt(12);
            out.writeInt(CANCEL_REQUEST);
            out.writeInt(1);
        }))).isEmpty();
        assertThat(session(query("select 1"), END)).containsExactly("T", "D", "C", "Z");
    }

    /// With secrets, a wrong password is refused as one, and anything but a whole password message is a protocol
    /// violation; none of them gets a session.
    @Test
    void onlyAPasswordMessageAnswersThePasswordRequest() throws IOException {
        writeSecret("secret", OWNER);
        writeSecret("secret.readonly", READ_ONLY);
        try (final PgServer guarded = PgServer.start(cdb, loopback(), Secrets.load(auth))) {
            final int port = guarded.port();
            final byte[] hello = startup(PROTOCOL_3);
            assertThat(conversation(port, hello, message('p', out -> text(out, "wrong"))))
                    .containsExactly("R", "E 28P01");
            assertThat(conversation(port, hello, message('Q'))).containsExactly("R", "E 08P01");
            assertThat(conversation(port, hello, message('p'))).containsExactly("R", "E 08P01");
            // a length past what a password may take is refused before any of it is read
            assertThat(conversation(port, hello, bytes(out -> {
                out.writeByte('p');
                out.writeInt(1 << 20);
            }))).containsExactly("R", "E 08P01");
            assertThat(conversation(port, hello, message('p', out -> out.writeByte('x'))))
                    .containsExactly("R", "E 08P01");
            assertThat(conversation(port, hello, message('p', out -> text(out, READ_ONLY)), END))
                    .startsWith("R", "R").endsWith("Z");
        }
    }

    /// A client that leaves before its password, or inside a message, takes nothing with it: the next one is served.
    @Test
    void aClientThatLeavesInTheMiddleIsForgotten() throws IOException {
        writeSecret("secret", OWNER);
        writeSecret("secret.readonly", READ_ONLY);
        try (final PgServer guarded = PgServer.start(cdb, loopback(), Secrets.load(auth))) {
            assertThat(conversation(guarded.port(), startup(PROTOCOL_3))).containsExactly("R");
        }
        assertThat(session(bytes(out -> {
            out.writeByte('Q');
            out.writeInt(100);
            out.write("insert".getBytes(StandardCharsets.US_ASCII));
        }))).isEmpty();
        assertThat(session(query("select 1"), END)).containsExactly("T", "D", "C", "Z");
    }

    /// At its limit of connections a server takes cancel requests and the offers to secure one, and closes any other
    /// startup without an answer: one of another length, or of the right length with another code.
    @Test
    void aFullServerTakesOnlyCancelRequests() throws IOException {
        final List<Socket> sessions = new ArrayList<>();
        try {
            for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
                final Socket socket = CdbServerAccessTest.Raw.open(server.port());
                sessions.add(socket);
                socket.getOutputStream().write(startup(PROTOCOL_3));
                assertThat(socket.getInputStream().read()).isEqualTo('R');
            }
            assertThat(conversation(startup(PROTOCOL_3))).isEmpty();
            assertThat(conversation(bytes(out -> {
                out.writeInt(8);
                out.writeInt(PROTOCOL_3);
            }))).isEmpty();
            assertThat(conversation(bytes(out -> {
                out.writeInt(8);
                out.writeInt(CANCEL_REQUEST);
            }))).isEmpty();
            // an offer to secure has no key: at the length of a cancel request it is not one
            for (final int offer : new int[] {SSL_REQUEST, GSSENC_REQUEST}) {
                assertThat(conversation(bytes(out -> {
                    out.writeInt(16);
                    out.writeInt(offer);
                    out.writeLong(0L);
                }))).as("offer %d", offer).isEmpty();
            }
        } finally {
            for (final Socket socket : sessions) {
                socket.close();
            }
        }
    }

    /// A port another process listens on fails the start, naming the address, on both doors.
    @Test
    void aPortInUseFailsTheStart() throws IOException {
        try (final ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final InetSocketAddress address = (InetSocketAddress) taken.getLocalSocketAddress();
            assertThatThrownBy(() -> PgServer.start(cdb, address)).isInstanceOf(CdbException.class)
                    .hasMessage("could not serve cdb over pg wire [address=" + address + ']')
                    .hasCauseInstanceOf(IOException.class);
            assertThatThrownBy(() -> CdbServer.start(cdb, address)).isInstanceOf(CdbException.class)
                    .hasMessage("could not serve cdb [address=" + address + ']')
                    .hasCauseInstanceOf(IOException.class);
        }
        assertThat(session(query("select 1"), END)).containsExactly("T", "D", "C", "Z");
    }

    private void writeSecret(final String name, final String secret) throws IOException {
        final Path file = Files.writeString(auth.resolve(name), secret + '\n', StandardCharsets.US_ASCII);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    // what the server answers to messages sent after a startup, its greeting left out
    private List<String> session(final byte[]... messages) throws IOException {
        final byte[][] sent = new byte[messages.length + 1][];
        sent[0] = startup(PROTOCOL_3);
        System.arraycopy(messages, 0, sent, 1, messages.length);
        final List<String> answers = conversation(sent);
        final int ready = answers.indexOf("Z");
        assertThat(ready).as(answers.toString()).isNotNegative();
        return answers.subList(ready + 1, answers.size());
    }

    private List<String> conversation(final byte[]... messages) throws IOException {
        return conversation(server.port(), messages);
    }

    // the type of each message the server sends until it closes, an error's with its code; the client's side is closed
    // after its last message
    static List<String> conversation(final int port, final byte[]... messages) throws IOException {
        final byte[] answer;
        try (final Socket socket = CdbServerAccessTest.Raw.open(port)) {
            for (final byte[] message : messages) {
                socket.getOutputStream().write(message);
            }
            socket.shutdownOutput();
            answer = socket.getInputStream().readAllBytes();
        }
        final List<String> types = new ArrayList<>();
        try (final DataInputStream in = new DataInputStream(new ByteArrayInputStream(answer))) {
            int type = in.read();
            while (type >= 0) {
                final byte[] body = in.readNBytes(in.readInt() - 4);
                types.add(type == 'E' ? "E " + code(body) : String.valueOf((char) type));
                type = in.read();
            }
        }
        return types;
    }

    // the field C of an ErrorResponse: fields of a letter and a text, each text ended by a zero byte
    private static String code(final byte[] body) {
        for (final String field : new String(body, StandardCharsets.UTF_8).split("\0")) {
            if (field.startsWith("C")) {
                return field.substring(1);
            }
        }
        throw new AssertionError("an error without a code");
    }

    static byte[] startup(final int protocol) throws IOException {
        final byte[] parameters = bytes(out -> {
            text(out, "user");
            text(out, "admin");
            out.writeByte(0);
        });
        return bytes(out -> {
            out.writeInt(8 + parameters.length);
            out.writeInt(protocol);
            out.write(parameters);
        });
    }

    static byte[] query(final String sql) throws IOException {
        return message('Q', out -> text(out, sql));
    }

    static byte[] parse(final String name, final String sql) throws IOException {
        return message('P', out -> {
            text(out, name);
            text(out, sql);
            out.writeShort(0);
        });
    }

    // a portal of a statement that takes no parameters, with the result formats asked for
    static byte[] bind(final String portal, final String statement, final int... formats) throws IOException {
        return message('B', out -> {
            text(out, portal);
            text(out, statement);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(formats.length);
            for (final int format : formats) {
                out.writeShort(format);
            }
        });
    }

    static byte[] execute(final String portal, final int maxRows) throws IOException {
        return message('E', out -> {
            text(out, portal);
            out.writeInt(maxRows);
        });
    }

    static byte[] describe(final char kind, final String name) throws IOException {
        return message('D', out -> {
            out.writeByte(kind);
            text(out, name);
        });
    }

    static byte[] message(final char type) {
        return new byte[] {(byte) type, 0, 0, 0, 4};
    }

    static byte[] message(final char type, final Body body) throws IOException {
        final byte[] content = bytes(body);
        return bytes(out -> {
            out.writeByte(type);
            out.writeInt(content.length + 4);
            out.write(content);
        });
    }

    static byte[] bytes(final Body body) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (final DataOutputStream out = new DataOutputStream(bytes)) {
            body.write(out);
        }
        return bytes.toByteArray();
    }

    static void text(final DataOutputStream out, final String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.writeByte(0);
    }

    static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }

    /// Writes the bytes of a message.
    @FunctionalInterface
    interface Body {

        void write(DataOutputStream out) throws IOException;
    }
}
