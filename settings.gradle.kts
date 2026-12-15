pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "camera-ui"

// Composite builds: sibling checkouts sit next to this repo.
//   ~/Android/micam-lisa/camera-ui
//   ~/Android/micam-lisa/camera-core
//   ~/Android/micam-lisa/eis-engine
//   ~/Android/micam-lisa/device-lisa-config
includeBuild("../camera-core") {
    dependencySubstitution {
        substitute(module("org.micam.lisa:camera-core")).using(project(":core"))
    }
}
includeBuild("../eis-engine") {
    dependencySubstitution {
        substitute(module("org.micam.lisa:eis-engine")).using(project(":eis"))
    }
}
includeBuild("../micam-native") {
    dependencySubstitution {
        substitute(module("org.micam.lisa:micam-native")).using(project(":micamnative"))
    }
}
includeBuild("../device-lisa-config") {
    dependencySubstitution {
        substitute(module("org.micam.lisa:device-lisa-config")).using(project(":lisaconfig"))
    }
}
include(":app")
