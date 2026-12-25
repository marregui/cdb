package dev.marregui.cdb.internal.store.partition;

import java.util.Optional;
import java.util.ServiceLoader;

import dev.marregui.cdb.CdbException;

/** Finds the {@link ParquetFormat} the program was started with. */
public final class ParquetFormats {

    private ParquetFormats() {
    }

    /** The reader of Parquet files that are no partition; refused when the program carries none. */
    public static ExternalParquet external() {
        return external(Installed.FORMAT);
    }

    /** The format on cdb's own classpath; refused when the program carries none. */
    public static ParquetFormat installed() {
        return required(Installed.FORMAT);
    }

    static ExternalParquet external(final Optional<ParquetFormat> found) {
        return found.orElseThrow(() -> new CdbException(
                "cannot use read_parquet without cdb-parquet on the classpath", -1)).external();
    }

    /** The format {@code loader} finds, empty when it finds none. */
    static Optional<ParquetFormat> find(final ClassLoader loader) {
        return ServiceLoader.load(ParquetFormat.class, loader).findFirst();
    }

    static ParquetFormat required(final Optional<ParquetFormat> found) {
        return found.orElseThrow(() -> new CdbException(
                "cannot use Parquet partitions without cdb-parquet on the classpath", -1));
    }

    // looked up at the first Parquet statement: a store without Parquet partitions never pays for it
    private static final class Installed {
        private static final Optional<ParquetFormat> FORMAT = find(ParquetFormats.class.getClassLoader());
    }
}
