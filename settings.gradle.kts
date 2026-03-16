
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "arb-engine"
include("arb-domain", "arb-cex", "arb-core", "arb-monitor", "arb-engine", "arb-app", "arb-persistence")
