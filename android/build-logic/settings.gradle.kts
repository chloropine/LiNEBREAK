dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral {
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                setUrl("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        gradlePluginPortal()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}
rootProject.name = "build-logic"
