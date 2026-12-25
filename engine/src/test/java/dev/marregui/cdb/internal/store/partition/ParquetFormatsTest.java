package dev.marregui.cdb.internal.store.partition;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The store finds Parquet support as a service, and says what is missing when the program carries none.
class ParquetFormatsTest {

    /// The class path of these tests holds the Parquet module: its format is found, and found once.
    @Test
    void findsTheFormatOnTheClassPath() {
        assertThat(ParquetFormats.installed()).isSameAs(ParquetFormats.installed());
    }

    /// The platform's class loader sees no cdb jar, as a program with the engine alone sees no Parquet module.
    @Test
    void refusesWhenTheProgramCarriesNone() {
        assertThatThrownBy(() -> ParquetFormats.required(
                ParquetFormats.find(ClassLoader.getPlatformClassLoader())))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("without cdb-parquet on the classpath");
        assertThatThrownBy(() -> ParquetFormats.external(
                ParquetFormats.find(ClassLoader.getPlatformClassLoader())))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot use read_parquet without cdb-parquet");
    }
}
