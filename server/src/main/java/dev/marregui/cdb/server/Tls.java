package dev.marregui.cdb.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Collections;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import dev.marregui.cdb.CdbException;

/**
 * The TLS identity both servers present, read from a folder: {@value #KEYSTORE}, a PKCS12 keystore holding one private
 * key and its certificate chain, and {@value #PASSWORD}, its password as UTF-8 text (one trailing line break ignored).
 * No keystore in the folder, or no folder, serves without TLS; a keystore without its password, one that does not
 * open, or one without a private key fails the start, naming the file.
 */
public final class Tls {

    /** The keystore's file name in the TLS folder. */
    public static final String KEYSTORE = "keystore.p12";
    /** The password's file name in the TLS folder. */
    public static final String PASSWORD = "keystore.password";

    private Tls() {
    }

    /** The context of the keystore in {@code dir}; null when {@code dir} is null or holds no {@value #KEYSTORE}. */
    public static SSLContext load(final Path dir) {
        if (dir == null || !Files.isRegularFile(dir.resolve(KEYSTORE))) {
            return null;
        }
        final Path keystore = dir.resolve(KEYSTORE);
        final Path passwordFile = dir.resolve(PASSWORD);
        if (!Files.isRegularFile(passwordFile)) {
            throw new CdbException("cannot serve TLS without the keystore's password [keystore=" + keystore
                    + ", missing=" + passwordFile + ']', -1);
        }
        final char[] password = password(passwordFile);
        try (final InputStream in = Files.newInputStream(keystore)) {
            final KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(in, password);
            boolean key = false;
            for (final String alias : Collections.list(store.aliases())) {
                key |= store.isKeyEntry(alias);
            }
            if (!key) {
                throw new CdbException("cannot serve TLS from a keystore without a private key [keystore=" + keystore
                        + ']', -1);
            }
            final KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } catch (final IOException | GeneralSecurityException e) {
            throw new CdbException("cannot open TLS keystore [keystore=" + keystore + ']', e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // the file's UTF-8 text, one trailing line break dropped, decoded straight into the array the caller clears: no
    // String of it is made
    private static char[] password(final Path file) {
        final byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (final IOException e) {
            throw new CdbException("cannot read the keystore's password [file=" + file + ']', e);
        }
        final CharBuffer chars = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes));
        Arrays.fill(bytes, (byte) 0);
        int n = chars.limit();
        if (n > 0 && chars.get(n - 1) == '\n') {
            n--;
            if (n > 0 && chars.get(n - 1) == '\r') {
                n--;
            }
        }
        final char[] password = new char[n];
        chars.get(0, password, 0, n);
        if (chars.hasArray()) {
            Arrays.fill(chars.array(), '\0');
        }
        return password;
    }
}
