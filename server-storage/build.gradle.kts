plugins {
    `java-library`
    `java-test-fixtures`
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":server-domain"))
    implementation(libs.hikari)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgresql)
    implementation(libs.postgresql)
    implementation(libs.serialization.json)
    testImplementation(libs.kotlin.test)
    testFixturesImplementation(libs.kotlin.test)
}

// Integration tests need PostgreSQL: LUMAFRAME_TEST_DATABASE_URL (locally tools/dev-db.sh, a service in CI).
tasks.withType<Test>().configureEach {
    val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")
    if (url.isNullOrBlank() && System.getenv("CI") == "true") {
        throw GradleException("LUMAFRAME_TEST_DATABASE_URL must be set in CI – integration tests must not be skipped")
    }
    url?.let { environment("LUMAFRAME_TEST_DATABASE_URL", it) }
}
