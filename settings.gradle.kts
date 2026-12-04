pluginManagement {
    repositories {
        mavenCentral {
            url = uri(providers.gradleProperty("mavenCentralMirrorUrl").get())
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral {
            url = uri(providers.gradleProperty("mavenCentralMirrorUrl").get())
        }
    }
}

rootProject.name = "java-chat"
