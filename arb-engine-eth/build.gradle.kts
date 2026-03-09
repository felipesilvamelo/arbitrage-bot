
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-domain"))
    implementation(project(":arb-cex"))
    implementation(project(":arb-core"))
    implementation(project(":arb-monitor"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.fasterxml.jackson.core:jackson-databind")
}
