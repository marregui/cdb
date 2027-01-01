// The database and its Java API. It needs nothing at run time but the JDK; the parquet module adds Parquet partitions.
plugins {
    `java-test-fixtures`
}

dependencies {
    testFixturesImplementation(libs.assertj)
    // the store's tests convert partitions, and some follow a commit from the server's doors to the files
    testImplementation(projects.parquet)
    testImplementation(projects.server)
    // StorageBudgetTest writes a Parquet file as another program would; the codecs cdb leaves out stay out here too
    testImplementation(libs.parquet.hadoop) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
        exclude(group = "com.github.luben", module = "zstd-jni")
    }
    testImplementation(libs.hadoop.client.api) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    // the tests of read_parquet write Snappy and Zstandard files with its compressors
    testImplementation(libs.aircompressor)
    // StoreApplyTest cancels waits over the PostgreSQL wire
    testImplementation(libs.postgresql.cosa)
    testImplementation(libs.lincheck)
    // SqlDifferentialTest's reference engine, in the test JVM only
    testImplementation(libs.duckdb.jdbc)
}

tasks.withType<Test>().configureEach {
    maxParallelForks = 3
}

// CI runs `test` as two jobs on each system: -PtestPart=1 takes a third of the classes and shares its job with every
// other task, -PtestPart=2 takes the rest. The hash of a class's name decides, so a new class is in exactly one part,
// unlisted.
val testPart = providers.gradleProperty("testPart").map { it.toInt() }.orNull
if (testPart != null) {
    require(testPart in 1..2) { "testPart is 1 or 2 [testPart=$testPart]" }
    tasks.test {
        val part = testPart
        exclude {
            val name = it.name.removeSuffix(".class").substringBefore('$')
            !it.isDirectory && (if (Math.floorMod(name.hashCode(), 3) == 0) 1 else 2) != part
        }
    }
}

// Under -ea Page.relend poisons a lent page and lends a new one, so the refill itself runs only with assertions off for
// Page: the borrowing operators' tests once more over refilled pages (record 9). The same tests run both ways on
// purpose: with assertions on a page kept too long shows at once, with them off pages are reused as in a user's server
val testPageReuse = tasks.register<Test>("testPageReuse") {
    description = "Runs the page-borrowing operators' tests with Page's assertions off, so lent pages are refilled"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    jvmArgs("-da:dev.marregui.cdb.internal.vector.Page")
    filter {
        // by name, so a new cursor's test joins the run: every cursor, and the operators tested through SQL
        listOf("*Cursor*Test", "AsOf*Test", "*Join*Test", "*Window*Test", "*Sort*Test", "*Limit*Test", "*GroupBy*Test")
            .forEach { includeTestsMatching("dev.marregui.cdb.internal.exec.$it") }
        // and the tests of other names that read through borrowed pages
        listOf("PageBorrowTest", "ParallelEquivalenceTest", "AggSymbolKeyTest", "TutorialFunctionsTest", "JsonEachTest",
            "JsonSubqueryTest", "SharedRowsTest")
            .forEach { includeTestsMatching("dev.marregui.cdb.internal.*.$it") }
        includeTestsMatching("dev.marregui.cdb.SharedWithTest")
    }
}
tasks.named("check") { dependsOn(testPageReuse) }
