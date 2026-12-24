// Kotlin client generated from the OpenAPI contract for the "Lumaframe" backend in the client.
// Source: server-api/src/main/resources/openapi/lumaframe-api.yaml. The generated code is not committed.
plugins {
    `java-library`
    `maven-publish`
    alias(libs.plugins.kotlin.serialization)
}

val openapiGenerator = configurations.create("openapiGenerator")
val spec = rootProject.file("server-api/src/main/resources/openapi/lumaframe-api.yaml")
val generatedDir = layout.buildDirectory.dir("generated/openapi")

dependencies {
    openapiGenerator(libs.openapi.generator.cli)
    api(libs.okhttp)
    api(libs.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(project(":server-api"))
    testImplementation(testFixtures(project(":server-storage")))
    testImplementation(libs.ktor.server.netty)
}

tasks.withType<Test>().configureEach {
    val url = System.getenv("LUMAFRAME_TEST_DATABASE_URL")
    if (url.isNullOrBlank() && System.getenv("CI") == "true") {
        throw GradleException("LUMAFRAME_TEST_DATABASE_URL must be set in CI – integration tests must not be skipped")
    }
    url?.let { environment("LUMAFRAME_TEST_DATABASE_URL", it) }
}

val generateClient =
    tasks.register<JavaExec>("generateClient") {
        description = "Generates the Kotlin client from the OpenAPI contract."
        classpath = openapiGenerator
        mainClass.set("org.openapitools.codegen.OpenAPIGenerator")
        inputs.file(spec)
        outputs.dir(generatedDir)
        doFirst { generatedDir.get().asFile.deleteRecursively() }
        args(
            "generate",
            "--generator-name",
            "kotlin",
            "--library",
            "jvm-okhttp4",
            "--input-spec",
            spec.absolutePath,
            "--output",
            generatedDir.get().asFile.absolutePath,
            "--package-name",
            "cz.klucon.lumaframe.server.client",
            "--additional-properties",
            "serializationLibrary=kotlinx_serialization,enumPropertyNaming=UPPERCASE,omitGradleWrapper=true,sourceFolder=src/main/kotlin",
            "--global-property",
            "apiTests=false,modelTests=false,apiDocs=false,modelDocs=false",
            "--skip-validate-spec",
        )
        // Kotlin 2.4 rejects reifying an intersection type in the generated ApiClient (openapi-generator 7.12) → explicit type.
        doLast {
            val client = generatedDir.get().file("src/main/kotlin/cz/klucon/lumaframe/server/client/infrastructure/ApiClient.kt").asFile
            val fixed =
                client.readText().replace(
                    "            parseDateToQueryString(value)",
                    "            parseDateToQueryString<Any>(value)",
                )
            check(fixed.contains("parseDateToQueryString<Any>(value)")) { "ApiClient.kt patch failed – did the generator change?" }
            client.writeText(fixed)
        }
    }

kotlin {
    sourceSets["main"].kotlin.srcDir(generatedDir.map { it.dir("src/main/kotlin") })
}
// Generated code is exempt from the "warnings are errors" rule (we do not control it); warnings are suppressed.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(false)
        suppressWarnings.set(true)
    }
}
tasks.named("compileKotlin") { dependsOn(generateClient) }
// Quality checks only for hand-written code (tests), not for generated code.
// The main source set contains only generated code.
tasks.matching { it.name.contains("OverMainSourceSet") || it.name.startsWith("ktlintMainSourceSet") }.configureEach { enabled = false }
extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
    source.setFrom("src/test/kotlin")
}

java { withSourcesJar() }
tasks.named("sourcesJar") { dependsOn(generateClient) }

publishing {
    publications {
        create<MavenPublication>("client") {
            artifactId = "lumaframe-server-api-client"
            from(components["java"])
            pom {
                name.set("Lumaframe Server API client")
                description.set("Kotlin client generated from the Lumaframe Server OpenAPI contract")
                licenses { license { name.set("AGPL-3.0-or-later") } }
            }
        }
    }
    repositories {
        // Package registry for CI builds; the URL and the token come from environment variables (no registry = no publishing).
        System.getenv("LUMAFRAME_PACKAGES_URL")?.takeIf { it.isNotBlank() }?.let { packagesUrl ->
            maven {
                name = "packages"
                url = uri(packagesUrl)
                credentials(HttpHeaderCredentials::class) {
                    name = "Authorization"
                    value = "token " + (System.getenv("LUMAFRAME_PACKAGES_TOKEN") ?: "")
                }
                authentication { create<HttpHeaderAuthentication>("header") }
            }
        }
    }
}
