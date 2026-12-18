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
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "BiliMind"

include(":app")
include(":core:common")
include(":core:network")
include(":core:database")
include(":core:security")
include(":core:ui")
include(":data:parser")
include(":data:download")
include(":data:media")
include(":data:asr")
include(":data:llm")
include(":data:rag")
include(":feature:home")
include(":feature:parse")
include(":feature:download")
include(":feature:transcript")
include(":feature:summary")
include(":feature:chat")
include(":feature:models")
include(":feature:settings")
include(":feature:library")
