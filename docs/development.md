# Developing cdb

cdb follows the [Java Coding Standard v2.0.3](https://github.com/marregui/java-standard/blob/v2.0.3/STANDARD.md), on
JDK 25 (`release = 25`), and depends on the JDK alone. It was extracted from comando with its history; the design
records in [adr](adr/) keep comando's numbers.

**The Apply section.**

| Part | cdb |
|---|---|
| 1. Version | v2.0.3, JDK 25 |
| 2. Hot paths | Per-row code, hot by its throughput: the store's ingest, apply and replay loops (`cdb.store`), the executor's kernels and cursors (`cdb.exec`), the server's row encoders and line-protocol parser (`cdb.serve`) |
| 3. Applied and enforced | G-10.10 (`-Xlint:all -Werror`, `serial` excluded); G-9.5 (`this-escape`); G-10.2, G-10.8's braces and G-10.11 (the standard's Checkstyle configuration in `config/checkstyle/checkstyle.xml`, main and test code); page borrowing (`CdbArchitectureTest`, record 179) |
| 4. Departures kept on purpose | As in comando's Apply section before the extraction: the store opens and maps its own column files and copies mappings in bulk; the applier, the timed log force and the query pool run platform threads (records 162, 165, 166); G-11.4: most tests draw from one printed seed; G-15.9: the store format is one-way since the write-ahead log (record 161), and an older engine refuses a newer store |
| 6. Project packages | `^dev\.marregui\.cdb\.` |
| 7. Preview features | None |
| 8. Doc comments in main code | `/** */` |
| 9. Nullability annotations | None; `org.jetbrains:annotations` `compileOnly` |
| 10. Licence header | None |
| 11. Logging | `System.Logger` (G-6.5) |
| 12. Test framework | JUnit Jupiter, AssertJ, ArchUnit, Lincheck |
| 14. Line limit | 120 characters (the default) |
