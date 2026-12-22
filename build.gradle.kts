// cdb: a columnar, time-partitioned database with one public facade, dev.marregui.cdb.Cdb.
plugins {
    `java-library`
    checkstyle
    jacoco
    alias(libs.plugins.shadow)
}

group = "dev.marregui"
// the release workflow passes -Pversion=<tag without v>; a local build is a snapshot
version = (findProperty("version") as String?).takeUnless { it == null || it == "unspecified" } ?: "0.0.0-SNAPSHOT"

repositories {
    mavenCentral()
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
    // every lint and doclint check as an error (G-10.10), this-escape included (G-9.5); serial excluded, as cdb
    // serializes no class; missing javadoc excluded, as G-10.4 asks for javadoc only where a contract can surprise
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Xdoclint:all/private,-missing", "-Werror"))
}

// the checks of the Java Coding Standard javac cannot make (G-10.2 final, G-10.8 braces, G-10.11 imports)
checkstyle {
    toolVersion = libs.versions.checkstyle.get()
    configFile = rootProject.file("config/checkstyle/checkstyle.xml")
    configProperties = mapOf("projectPackagePattern" to "^dev\\.marregui\\.cdb\\.")
    maxWarnings = 0
    isIgnoreFailures = false
}

// Checkstyle's ANTLR parser cache peaked near 500 MB live; its 512 MB default failed with an OutOfMemoryError
tasks.withType<Checkstyle>().configureEach {
    maxHeapSize = "1g"
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

// the release version, read by SELECT version() and by whoever runs the jar
tasks.jar {
    dependsOn(tasks.shadowJar)
    archiveClassifier = "thin"
    manifest {
        attributes("Implementation-Title" to "cdb", "Implementation-Version" to project.version)
    }
}

// Keep the published jar self-contained for both the standalone server and existing embedded callers.
tasks.shadowJar {
    archiveClassifier = ""
    // Keep the archive libraries and logging provider private to CDB when the jar is embedded.
    relocate("org.apache.parquet", "dev.marregui.cdb.internal.parquet")
    relocate("org.apache.hadoop", "dev.marregui.cdb.internal.hadoop")
    relocate("org.slf4j", "dev.marregui.cdb.internal.slf4j")
    // Archive dependencies must not replace the embedding application's JVM-wide providers.
    exclude("META-INF/services/javax.xml.stream.*", "META-INF/services/sun.net.spi.*")
    // Archive files use local streams. The server and cluster defaults are outside that path.
    exclude(
        "webapps/**", "yarn-default.xml", "yarn-default-*.xml", "mapred-default.xml",
        "hdfs-default.xml", "hdfs-rbf-default.xml", "httpfs-default.xml", "capacity-scheduler.xml",
        "hadoop-metrics2-*.properties", "kms-*.xml",
    )
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching(listOf("META-INF/services/**", "META-INF/LICENSE*", "META-INF/NOTICE*")) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    append("META-INF/LICENSE")
    append("META-INF/NOTICE")
    append("META-INF/LICENSE.txt")
    append("META-INF/NOTICE.txt")
    manifest {
        attributes("Multi-Release" to "true")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    maxParallelForks = 3
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    compileOnly(libs.annotations)
    implementation(libs.parquet.hadoop) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
        exclude(group = "com.github.luben", module = "zstd-jni")
    }
    implementation(libs.hadoop.client.api) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    runtimeOnly(libs.hadoop.client.runtime) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    runtimeOnly(libs.slf4j.jdk14)
    testCompileOnly(libs.annotations)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.archunit)
    testImplementation(libs.postgresql.cosa)
    testImplementation(libs.lincheck)
}

tasks.named<Test>("test") {
    // the corpus of query shapes lives outside the repository; CorpusParseTest skips when it is absent
    System.getenv("CDB_CORPUS")?.let { systemProperty("cdb.corpus", it) }
    // StorePowerCutTest: CDB_POWERCUT_SEED replays a printed seed, CDB_POWERCUT_FULL=true runs every image it has
    System.getenv("CDB_POWERCUT_SEED")?.let { systemProperty("cdb.powercut.seed", it) }
    System.getenv("CDB_POWERCUT_FULL")?.let { systemProperty("cdb.powercut.full", it) }
    // StoreWalTest's differential: CDB_WAL_SEED replays a printed seed
    System.getenv("CDB_WAL_SEED")?.let { systemProperty("cdb.wal.seed", it) }
    // PartitionRewriteModelTest: CDB_REWRITE_SEED replays a printed seed
    System.getenv("CDB_REWRITE_SEED")?.let { systemProperty("cdb.rewrite.seed", it) }
    // ParquetPartitionCodecTest: CDB_PARQUET_CODEC_SEED replays the generated text.
    System.getenv("CDB_PARQUET_CODEC_SEED")?.let { systemProperty("cdb.parquet.codec.seed", it) }
    // JsonSchemaDifferentialTest: CDB_JSON_SCHEMA_SEED replays a printed seed
    System.getenv("CDB_JSON_SCHEMA_SEED")?.let { systemProperty("cdb.json.schema.seed", it) }
    // StoreApplyEquivalenceTest: CDB_APPLY_SEED replays a printed seed
    System.getenv("CDB_APPLY_SEED")?.let { systemProperty("cdb.apply.seed", it) }
    // ParallelEquivalenceTest: CDB_PARALLEL_SEED0/1 replay a printed seed pair, CDB_PARALLEL_QUERIES runs more queries
    System.getenv("CDB_PARALLEL_SEED0")?.let { systemProperty("cdb.parallel.seed0", it) }
    System.getenv("CDB_PARALLEL_SEED1")?.let { systemProperty("cdb.parallel.seed1", it) }
    // BackupRunnerTest: CDB_BACKUP_SEED0/1 replay a printed seed pair
    System.getenv("CDB_BACKUP_SEED0")?.let { systemProperty("cdb.backup.seed0", it) }
    System.getenv("CDB_BACKUP_SEED1")?.let { systemProperty("cdb.backup.seed1", it) }
    System.getenv("CDB_PARALLEL_QUERIES")?.let { systemProperty("cdb.parallel.queries", it) }
    // DestructiveStressTest, DestructiveHttpTest: CDB_DESTRUCTIVE_SEED0/1 replay a printed seed pair
    System.getenv("CDB_DESTRUCTIVE_SEED0")?.let { systemProperty("cdb.destructive.seed0", it) }
    System.getenv("CDB_DESTRUCTIVE_SEED1")?.let { systemProperty("cdb.destructive.seed1", it) }
    // TimestampNsMirrorTest: CDB_TIMESTAMP_NS_SEED replays a printed seed
    System.getenv("CDB_TIMESTAMP_NS_SEED")?.let { systemProperty("cdb.timestampNs.seed", it) }
    // the other tests' one printed seed: CDB_<NAME>_SEED replays it as cdb.<name>.seed
    for (name in listOf("agg", "arena", "block", "exchange", "exec", "ingest", "join_pushdown", "parallel", "parquet", "pg", "pool", "refine", "sample_symbol", "scan", "scan_term_error", "serve", "store", "symbolkey")) {
        System.getenv("CDB_${name.uppercase()}_SEED")?.let { systemProperty("cdb.$name.seed", it) }
    }
}

// Under -ea Page.relend poisons a lent page and lends a new one, so the refill itself runs only with assertions off for
// Page: the borrowing operators' tests once more over refilled pages (record 9)
val testPageReuse = tasks.register<Test>("testPageReuse") {
    description = "Runs the page-borrowing operators' tests with Page's assertions off, so lent pages are refilled"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    jvmArgs("-da:dev.marregui.cdb.exec.Page")
    filter {
        listOf("PageBorrowTest", "FilterCursorTest", "ProjectCursorTest", "GroupByCursorTest", "SampleByCursorTest",
            "DistinctCursorTest", "SortCursorTest", "SortCursorTopKTest", "LatestOnCursorTest", "ParallelEquivalenceTest",
            "ParallelGroupByTest", "AggSymbolKeyTest", "TutorialFunctionsTest", "ScanCursorTest", "JsonEachTest",
            "JsonSubqueryTest")
            .forEach { includeTestsMatching("dev.marregui.cdb.exec.$it") }
    }
}
tasks.named("check") { dependsOn(testPageReuse) }

// ./gradlew serve -Proot=<folder> -Pport=9100 [-PpgPort=8813] [-Pbind=<address>]: a cdb server from the sources;
// pgPort adds the PostgreSQL wire, bind is the address of both (127.0.0.1 unless set; with no --auth-dir passed,
// CdbServe refuses a non-loopback address); the default root is the folder comando opens for a cdb connection
tasks.register<JavaExec>("serve") {
    group = "application"
    description = "Serves a cdb folder over HTTP (/exec, /write), and the PostgreSQL wire when -PpgPort is set"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.marregui.cdb.CdbServe")
    args(
        (findProperty("root") ?: "${System.getProperty("user.home")}/.comando/cdb").toString(),
        (findProperty("port") ?: "9100").toString(),
    )
    findProperty("pgPort")?.let { args("--pg-port", it.toString()) }
    findProperty("bind")?.let { args("--bind", it.toString()) }
}
