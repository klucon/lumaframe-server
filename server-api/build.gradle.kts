plugins {
    `java-library`
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":server-domain"))
    api(project(":server-auth"))
    api(project(":server-platform"))
    api(project(":server-library"))
    api(project(":server-playback"))
    api(project(":server-extensions"))
    api(libs.ktor.server.core)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(testFixtures(project(":server-storage")))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.serialization.json)
}

tasks.withType<Test>().configureEach {
    val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")
    if (url.isNullOrBlank() && System.getenv("CI") == "true") {
        throw GradleException("LUMAFRAME_TEST_DATABASE_URL must be set in CI – integration tests must not be skipped")
    }
    url?.let { environment("LUMAFRAME_TEST_DATABASE_URL", it) }
}
