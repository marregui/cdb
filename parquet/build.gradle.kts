// Detached partitions kept as Parquet files: the engine finds this module's ParquetFormat as a service.
dependencies {
    implementation(projects.engine)
    implementation(libs.parquet.hadoop) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
        exclude(group = "com.github.luben", module = "zstd-jni")
    }
    // decodes the Snappy and Zstandard pages of read_parquet, in place of the native codecs left out here
    implementation(libs.aircompressor)
    implementation(libs.hadoop.client.api) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    runtimeOnly(libs.hadoop.client.runtime) {
        exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    runtimeOnly(libs.slf4j.jdk14)
    testImplementation(testFixtures(projects.engine))
}
