// Detached partitions kept as Parquet files: the engine finds this module's ParquetFormat as a service.
dependencies {
    implementation(projects.engine)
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
    testImplementation(testFixtures(projects.engine))
}
