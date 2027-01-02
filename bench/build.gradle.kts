// The benchmarks of cdb's packages, one package at a time, and the tests that count what those packages do under the
// same loads. No other module needs this one, and no release holds it. README.md says what is measured and how.
dependencies {
    implementation(projects.engine)
    implementation(libs.jmh.core)
    annotationProcessor(libs.jmh.processor)
    testImplementation(testFixtures(projects.engine))
}

// ./gradlew :bench:benchFolder: what tools/perf/perf.py runs, in build/perf: the benchmarks and JMH in lib/, and apart
// from them the engine they were compiled with, so that the engine of another commit can take its place
tasks.register<Sync>("benchFolder") {
    group = "verification"
    description = "Puts the benchmarks, JMH and the engine's jar in build/perf, for tools/perf/perf.py"
    val engine = project(":engine").tasks.named<Jar>("jar")
    into(layout.buildDirectory.dir("perf"))
    from(engine) { rename { "engine.jar" } }
    from(tasks.jar) { into("lib") }
    from(configurations.runtimeClasspath.map { it.filter { jar -> !jar.name.startsWith("cdb-engine-") } }) {
        into("lib")
    }
}
