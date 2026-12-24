// Library scanner: recognition of canonical names, NFO, local images, catalog synchronisation (MEDIA-PIPELINE.md).
plugins { `java-library` }

dependencies {
    api(project(":server-domain"))
    api(project(":server-storage"))
    api(project(":server-platform"))
    implementation(libs.slf4j.api)
    implementation(libs.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(testFixtures(project(":server-storage")))
}

tasks.withType<Test>().configureEach {
    val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")
    if (url.isNullOrBlank() && System.getenv("CI") == "true") {
        throw GradleException("LUMAFRAME_TEST_DATABASE_URL must be set in CI – integration tests must not be skipped")
    }
    url?.let { environment("LUMAFRAME_TEST_DATABASE_URL", it) }
}
