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
                includeGroup("com.samsung.android.health")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "sdk-consumer"
include(":app")
