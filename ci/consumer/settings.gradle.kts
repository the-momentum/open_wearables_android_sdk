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
        mavenLocal {
            content {
                includeGroup("com.openwearables.health")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "sdk-consumer"
include(":app")
