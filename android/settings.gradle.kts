// Module list is fixed in Phase 0 so parallel area agents never edit this file.
pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral {
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                setUrl("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral {
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                setUrl("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
    }
}

rootProject.name = "LiNEBREAK"

include(
    ":app",
    ":core",
    ":server",
    ":feature:session",
    ":feature:transcript",
    ":feature:composer",
    ":feature:drawer",
    ":feature:settings",
    ":feature:media",
    ":feature:system",
    ":devtools",
)
