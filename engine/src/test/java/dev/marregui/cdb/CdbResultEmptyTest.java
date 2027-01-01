package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A result without a row.
class CdbResultEmptyTest {

    /// It has its columns, and no value to read.
    @Test
    void hasNoValueToRead(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (id LONG)");
            final CdbResult result = cdb.run("SELECT id FROM t");
            assertThat(result.rowCount()).isZero();
            assertThatThrownBy(() -> result.getLong(0, 0)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> result.isNull(0, 0)).isInstanceOf(IndexOutOfBoundsException.class);
        }
    }
}
