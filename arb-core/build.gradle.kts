plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-domain"))
    implementation(project(":arb-cex"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.web3j:core:4.10.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.configcat:configcat-java-client:9.4.2")
    implementation("io.github.microutils:kotlin-logging-jvm:3.0.5")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
    testImplementation("io.mockk:mockk:1.13.8")
    testImplementation("org.assertj:assertj-core:3.24.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    reports.html.required.set(false) // Workaround: Gradle HTML report fails with Portuguese chars in test names
}
