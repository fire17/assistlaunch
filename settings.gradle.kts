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
rootProject.name = "assistlaunch"
// Module is deliberately not named "app" (LiveMind's apk-autoship watches */app/build/outputs).
include(":assistlaunch")
