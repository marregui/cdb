# cdb

A columnar, time-partitioned database in Java, JDK only: SQL over HTTP (`/exec`), ILP ingestion (`/write`) and the
PostgreSQL wire. Extracted from [comando](https://github.com/marregui/comando), which embeds it.

- Guide: [docs/cdb.md](docs/cdb.md); SQL: [docs/cdb-sql.md](docs/cdb-sql.md); design records: [docs/adr](docs/adr).
- Build: `./gradlew build` (JDK 25). A tag `v<version>` releases `cdb-<version>.jar` with its `SHA256SUMS`.
- Licence: Apache 2.0.
