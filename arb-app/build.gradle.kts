
plugins {
    id("org.springframework.boot")
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation(project(":arb-monitor"))
    implementation(project(":arb-engine-eth"))
    implementation(project(":arb-engine-alt"))
    implementation("org.springframework.boot:spring-boot-starter")
}
