pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}
rootProject.name = "lumaframe-server"
include(":server-domain", ":server-platform", ":server-storage", ":server-auth", ":server-library", ":server-extensions", ":server-playback", ":server-api", ":server-api-client", ":server-app")
