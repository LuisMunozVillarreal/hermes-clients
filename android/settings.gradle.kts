pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Six cold unit-test runners can hit Maven Central's rate limit on this large JAR.
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                content { includeModule("org.robolectric", "nativeruntime-dist-compat") }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "HermesClients"
include(":app")
