pluginManagement {
    repositories {
        google()
        // Parallel cold runners can exhaust Central's rate limit even on plugin dependencies.
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "HermesClients"
include(":app")
// Only acceptance builds request this standalone driver. Keep it out of normal app builds.
if (gradle.startParameter.taskNames.any { it.removePrefix(":").startsWith("automation:") }) {
    include(":automation")
}
