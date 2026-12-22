rootProject.name = "hiki"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":latexparser")
include(":core")
include(":storage")
include(":server")
include(":app")
include(":androidApp")
