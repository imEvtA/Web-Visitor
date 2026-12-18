plugins {
    id("java-library")
}

dependencies {
    api(project(":libs:common-contracts"))
    api("com.google.re2j:re2j:1.8")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
