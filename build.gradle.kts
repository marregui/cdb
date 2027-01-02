// cdb: a columnar, time-partitioned database. The modules: engine (the database and its Java API, dev.marregui.cdb.Cdb),
// parquet (partitions kept as Parquet files, optional to the engine) and server (HTTP and the PostgreSQL wire). This
// project packs the three into the runnable jar and holds the tests of the rules between them.
plugins {
    `java-library`
    alias(libs.plugins.shadow)
}

// What the tests are told from outside: a seed to replay, a size, the path of a corpus. The environment variable
// CDB_<NAME>_<SETTING> and Gradle's own -Dcdb.<name>.<setting> reach every test JVM as the property a test reads.
val testVariables = providers.environmentVariablesPrefixedBy("CDB_")
val gradleProperties = providers.systemPropertiesPrefixedBy("cdb.")

// The properties a variable stands for. Its underscores do not say how the property joins the words of its name, so
// it is given in the three spellings in use: CDB_JSON_SCHEMA_SEED is cdb.json.schema.seed, cdb.json_schema.seed and
// cdb.jsonSchema.seed. TestPropertiesTest checks that every property read by a test has one of them.
fun testProperties(variable: String): Set<String> {
    val words = variable.removePrefix("CDB_").lowercase().split('_')
    val name = words.dropLast(1)
    if (name.isEmpty()) {
        return setOf("cdb.${words.last()}")
    }
    val camel = name.first() + name.drop(1).joinToString("") { word -> word.replaceFirstChar { it.uppercase() } }
    return setOf(name.joinToString("."), name.joinToString("_"), camel).map { "cdb.$it.${words.last()}" }.toSet()
}

// Prints what a test class wrote to standard output once one of its tests has failed: its seeds are there.
class FailedOutput : TestListener, TestOutputListener {
    private val written = HashMap<String, StringBuilder>()

    @Synchronized
    override fun onOutput(test: TestDescriptor, event: TestOutputEvent) {
        val name = test.className
        if (name != null && event.destination == TestOutputEvent.Destination.StdOut) {
            written.getOrPut(name) { StringBuilder() }.append(event.message)
        }
    }

    @Synchronized
    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        val name = suite.className
        // a suite inside the class, such as a parameterized method, is not its end
        if (name == null || suite.parent?.className == name) {
            return
        }
        val output = written.remove(name)
        if (output != null && result.resultType == TestResult.ResultType.FAILURE) {
            println("\n$name wrote to standard output:\n$output")
        }
    }

    override fun beforeSuite(suite: TestDescriptor) = Unit
    override fun beforeTest(test: TestDescriptor) = Unit
    override fun afterTest(test: TestDescriptor, result: TestResult) = Unit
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
        // a variable that no test reads changes nothing; what -D gives wins over the environment
        testVariables.get().forEach { (variable, value) ->
            testProperties(variable).forEach { systemProperty(it, value) }
        }
        gradleProperties.get().forEach { (name, value) -> systemProperty(name, value) }
        val failedOutput = FailedOutput()
        addTestListener(failedOutput)
        addTestOutputListener(failedOutput)
    }
}

dependencies {
    implementation(projects.engine)
    implementation(projects.parquet)
    implementation(projects.server)
    testImplementation(libs.archunit)
}

// TestPropertiesTest reads the test sources of every module, and compares the properties they read with what
// testProperties makes of variables of one to six words: CDB_A, CDB_A_B and so on
tasks.test {
    inputs.files(fileTree(rootDir) { include("src/test*/**/*.java", "*/src/test*/**/*.java") })
        .withPropertyName("testSources").withPathSensitivity(PathSensitivity.RELATIVE)
    val samples = (1..6).map { words -> "CDB_" + ('A'..'F').take(words).joinToString("_") }
    systemProperty("forwarded.samples", samples.flatMap { testProperties(it) }.joinToString(","))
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

// ./gradlew coverageReport [-PcoverageData=<folder>]: one JaCoCo report over the three modules, from what the tests of
// every module ran: the execution data under the folder, as CI brings it from its test jobs, or the data this
// checkout's own test runs left. It runs no test itself; tools/coverage/coverage.py compares it with config/coverage
tasks.register<JacocoReport>("coverageReport") {
    group = "verification"
    description = "Reports the coverage of all modules from the execution data the test tasks left"
    val data = fileTree((findProperty("coverageData") ?: rootDir).toString()) { include("**/build/jacoco/*.exec") }
    executionData(data)
    // the benchmarks are no part of cdb, and no test runs them
    subprojects.filter { it.name != "bench" }.forEach { module ->
        val main = provider { module.extensions.getByType<SourceSetContainer>()["main"] }
        sourceDirectories.from(main.map { it.java.sourceDirectories })
        classDirectories.from(main.map { it.output.classesDirs })
    }
    reports {
        xml.required = true
        html.required = true
    }
    // a report without data would say that nothing is covered, and the plugin's own condition skips the task then: an
    // earlier run's report would stand for this one
    setOnlyIf { true }
    doFirst { require(!data.isEmpty) { "no execution data, run the tests first [folder=${data.dir}]" } }
    // the data may be there or not, and the tests of this checkout, if they run in the same build, write it
    mustRunAfter(allprojects.map { it.tasks.withType<Test>() })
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
