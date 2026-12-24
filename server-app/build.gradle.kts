plugins {
    application
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":server-api"))
    implementation(project(":server-storage"))
    implementation(project(":server-platform"))
    implementation(project(":server-auth"))
    implementation(project(":server-library"))
    implementation(project(":server-extensions"))
    implementation(libs.ktor.server.netty)
    implementation(libs.logback)
    implementation(libs.jmdns)
    implementation(libs.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(testFixtures(project(":server-storage")))
}

// The server does not use Netty's native HTTP/3 libraries (QUIC, all platforms) – HTTP/3 is handled by the reverse proxy.
// Note: kqueue cannot be excluded, Ktor checks its classes at startup even on Linux (verified by a crash in the image).
configurations.named("runtimeClasspath") {
    exclude(group = "io.netty", module = "netty-codec-native-quic")
}

application {
    mainClass.set("cz.klucon.lumaframe.server.app.MainKt")
    applicationName = "lumaframe-server"
}

// Web interface (Svelte). A prebuilt web can be passed with -Plumaframe.webDist=<folder> (CI, Docker build);
// otherwise it is built with npm ci + vite build. The result is bundled into the JAR as /web.
val webSource = rootProject.layout.projectDirectory.dir("web")
val webOut = layout.buildDirectory.dir("web")
val prebuiltWeb = providers.gradleProperty("lumaframe.webDist")
val buildWeb =
    tasks.register<Exec>("buildWeb") {
        onlyIf("no prebuilt web was passed") { !prebuiltWeb.isPresent }
        workingDir(webSource)
        inputs.files(
            webSource.file("package.json"),
            webSource.file("package-lock.json"),
            webSource.file("vite.config.js"),
            webSource.file("index.html"),
        )
        inputs.dir(webSource.dir("src"))
        outputs.dir(webOut)
        environment("LUMAFRAME_WEB_OUT", webOut.get().asFile.absolutePath)
        commandLine("sh", "-c", "npm ci --no-audit --no-fund --loglevel=error && npm run build -- --logLevel warn")
    }

tasks.processResources {
    if (prebuiltWeb.isPresent) {
        from(prebuiltWeb.map { rootProject.file(it) }) { into("web") }
    } else {
        from(buildWeb) { into("web") }
    }
    val v = project.version.toString()
    inputs.property("version", v)
    filesMatching("lumaframe-version.properties") { expand("version" to v) }
}
