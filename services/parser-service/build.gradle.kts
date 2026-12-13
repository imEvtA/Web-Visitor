plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":libs:common-contracts"))
    implementation(project(":libs:common-valkey"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
