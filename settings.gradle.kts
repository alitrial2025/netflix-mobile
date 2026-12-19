pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    // GitHub runners share Central's IP quota. Keep Central as fallback.
    if (System.getenv("GITHUB_ACTIONS") == "true") {
      maven("https://maven-central.storage-download.googleapis.com/maven2")
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    // GitHub runners share Central's IP quota. Keep Central as fallback.
    if (System.getenv("GITHUB_ACTIONS") == "true") {
      maven("https://maven-central.storage-download.googleapis.com/maven2")
    }
    mavenCentral()
  }
}

rootProject.name = "Netflix"

include(":app")
