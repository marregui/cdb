// cdb as a process: HTTP, the line protocol and the PostgreSQL wire over the engine.
dependencies {
    api(projects.engine)
    // CdbServe serves and restores roots that hold Parquet partitions
    runtimeOnly(projects.parquet)
    testImplementation(testFixtures(projects.engine))
    // the client the wire tests connect with
    testImplementation(libs.postgresql.cosa)
}
