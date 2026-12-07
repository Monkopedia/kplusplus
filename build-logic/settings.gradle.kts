// The root build's typed build logic (#299), included from ../settings.gradle.kts's
// pluginManagement. Plugin-only: it contributes the `kplusplus.feature-matrix` plugin and
// shares the root version catalog.
rootProject.name = "build-logic"

pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}
