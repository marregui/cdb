// cdb: a columnar, time-partitioned database. The modules: engine (the database and its Java API, dev.marregui.cdb.Cdb),
// parquet (partitions kept as Parquet files, optional to the engine) and server (HTTP and the PostgreSQL wire). This
// project packs the three into the runnable jar and holds the tests of the rules between them.
plugins {
    `java-library`
    alias(libs.plugins.shadow)
}

allprojects {
    apply(plugin = "java-library")
    apply(plugin = "checkstyle")
    apply(plugin = "jacoco")

    group = "dev.marregui"
    // the release workflow passes -Pversion=<tag without v>; a local build is a snapshot
    version = (findProperty("version") as String?).takeUnless { it == null || it == "unspecified" } ?: "0.0.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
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
    extensions.configure<CheckstyleExtension> {
        toolVersion = rootProject.libs.versions.checkstyle.get()
        configFile = rootProject.file("config/checkstyle/checkstyle.xml")
        configProperties = mapOf("projectPackagePattern" to "^dev\\.marregui\\.cdb\\.")
        maxWarnings = 0
        isIgnoreFailures = false
    }

    // Checkstyle's ANTLR parser cache peaked near 500 MB live; its 512 MB default failed with an OutOfMemoryError
    tasks.withType<Checkstyle>().configureEach {
        maxHeapSize = "1g"
    }

    extensions.configure<JacocoPluginExtension> {
        toolVersion = rootProject.libs.versions.jacoco.get()
    }

    // the release version, read by SELECT version() and by whoever runs the jar
    tasks.named<Jar>("jar") {
        archiveBaseName = if (project == rootProject) "cdb" else "cdb-${project.name}"
        manifest {
            attributes("Implementation-Title" to archiveBaseName.get(), "Implementation-Version" to project.version)
        }
    }

    dependencies {
        "compileOnly"(rootProject.libs.annotations)
        "testCompileOnly"(rootProject.libs.annotations)
        "testImplementation"(platform(rootProject.libs.junit.bom))
        "testImplementation"(rootProject.libs.junit.jupiter)
        "testImplementation"(rootProject.libs.assertj)
        "testRuntimeOnly"(rootProject.libs.junit.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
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
        // JsonSchemaDifferentialTest, JsonSchemaErrorsTest: CDB_JSON_SCHEMA_SEED replays a printed seed
        System.getenv("CDB_JSON_SCHEMA_SEED")?.let { systemProperty("cdb.json.schema.seed", it) }
        // StoreApplyEquivalenceTest: CDB_APPLY_SEED replays a printed seed
        System.getenv("CDB_APPLY_SEED")?.let { systemProperty("cdb.apply.seed", it) }
        // ArrowWriterTest: CDB_ARROW_SEED replays a printed seed
        System.getenv("CDB_ARROW_SEED")?.let { systemProperty("cdb.arrow.seed", it) }
        // ParallelEquivalenceTest: CDB_PARALLEL_SEED0/1 replay a printed seed pair, CDB_PARALLEL_QUERIES runs more queries
        System.getenv("CDB_PARALLEL_SEED0")?.let { systemProperty("cdb.parallel.seed0", it) }
        System.getenv("CDB_PARALLEL_SEED1")?.let { systemProperty("cdb.parallel.seed1", it) }
        // SqlDifferentialTest, SqlTimeLoopsTest: CDB_SQL_SEED0/1 replay a printed seed pair
        System.getenv("CDB_SQL_SEED0")?.let { systemProperty("cdb.sql.seed0", it) }
        System.getenv("CDB_SQL_SEED1")?.let { systemProperty("cdb.sql.seed1", it) }
        // SqlDifferentialTest alone: CDB_SQL_STATEMENTS runs more statements
        System.getenv("CDB_SQL_STATEMENTS")?.let { systemProperty("cdb.sql.statements", it) }
        // BackupRunnerTest: CDB_BACKUP_SEED0/1 replay a printed seed pair
        System.getenv("CDB_BACKUP_SEED0")?.let { systemProperty("cdb.backup.seed0", it) }
        System.getenv("CDB_BACKUP_SEED1")?.let { systemProperty("cdb.backup.seed1", it) }
        System.getenv("CDB_PARALLEL_QUERIES")?.let { systemProperty("cdb.parallel.queries", it) }
        // DestructiveStressTest, DestructiveHttpTest: CDB_DESTRUCTIVE_SEED0/1 replay a printed seed pair
        System.getenv("CDB_DESTRUCTIVE_SEED0")?.let { systemProperty("cdb.destructive.seed0", it) }
        System.getenv("CDB_DESTRUCTIVE_SEED1")?.let { systemProperty("cdb.destructive.seed1", it) }
        // ReplaceWhereTest: CDB_REPLACE_SEED0/1 replay a printed seed pair
        System.getenv("CDB_REPLACE_SEED0")?.let { systemProperty("cdb.replace.seed0", it) }
        System.getenv("CDB_REPLACE_SEED1")?.let { systemProperty("cdb.replace.seed1", it) }
        // TimestampNsMirrorTest: CDB_TIMESTAMP_NS_SEED replays a printed seed
        System.getenv("CDB_TIMESTAMP_NS_SEED")?.let { systemProperty("cdb.timestampNs.seed", it) }
        // the other tests' one printed seed: CDB_<NAME>_SEED replays it as cdb.<name>.seed
        for (name in listOf("agg", "arena", "array_wire", "binary_wire", "block", "exchange", "exec", "generated", "ingest", "join_pushdown", "parallel", "parquet", "parquet_binary", "pg", "pool", "refine", "sample_symbol", "scan", "scan_term_error", "serve", "store", "symbolkey")) {
            System.getenv("CDB_${name.uppercase()}_SEED")?.let { systemProperty("cdb.$name.seed", it) }
        }
    }
}

dependencies {
    implementation(projects.engine)
    implementation(projects.parquet)
    implementation(projects.server)
    testImplementation(libs.archunit)
}

// the runnable jar is the shadow jar; this project has no classes of its own
tasks.jar {
    enabled = false
}

// Keep the published jar self-contained for both the standalone server and existing embedded callers.
tasks.shadowJar {
    archiveClassifier = ""
    // Keep the archive libraries and logging provider private to CDB when the jar is embedded.
    relocate("org.apache.parquet", "dev.marregui.cdb.internal.shaded.parquet")
    relocate("org.apache.hadoop", "dev.marregui.cdb.internal.shaded.hadoop")
    relocate("io.airlift.compress", "dev.marregui.cdb.internal.shaded.aircompressor")
    relocate("org.slf4j", "dev.marregui.cdb.internal.shaded.slf4j")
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
        attributes(
            "Implementation-Title" to "cdb", "Implementation-Version" to project.version, "Multi-Release" to "true",
        )
    }
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}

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
