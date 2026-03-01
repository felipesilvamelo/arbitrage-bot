// Pure Kotlin domain module — no Spring Boot or Web3j runtime dependencies.
// Plugins (kotlin/jvm, dependency-management) are applied via the root subprojects {} block;
// no infrastructure JARs are added here so the module stays framework-agnostic.
plugins {
    kotlin("jvm")
}
