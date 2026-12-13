plugins {
    id("java-library")
}

dependencies {
    api(project(":libs:common-contracts"))
    implementation("at.yawk.lz4:lz4-java:1.10.1")
    implementation("com.github.luben:zstd-jni:1.5.7-2")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
