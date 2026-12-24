import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
}

val buildRoot = System.getenv("LUMAFRAME_SERVER_BUILD")

allprojects {
    group = "cz.klucon.lumaframe.server"
    version = providers.gradleProperty("lumaframeVersion").getOrElse("0.1.0-dev")
    if (buildRoot != null) layout.buildDirectory.set(file("$buildRoot/${project.path.trim(':').ifEmpty { "root" }}"))
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    apply(plugin = "dev.detekt")
    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
            allWarningsAsErrors.set(true)
        }
    }
    extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
        buildUponDefaultConfig.set(true)
        config.setFrom(rootProject.file("config/detekt.yml"))
    }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}
