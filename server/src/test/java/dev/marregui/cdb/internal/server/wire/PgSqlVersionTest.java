package dev.marregui.cdb.internal.server.wire;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// `SELECT version()` keeps the PostgreSQL prefix drivers parse and names cdb's release.
class PgSqlVersionTest {

    /// Run from classes, with no jar manifest, the release reads `dev`.
    @Test
    void versionNamesPostgresThenCdbsRelease() {
        assertThat(PgSql.VERSION).isEqualTo("PostgreSQL 12.3, compiled by cdb dev, 64-bit");
    }
}
