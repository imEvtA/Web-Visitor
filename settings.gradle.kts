rootProject.name = "web-visitor"

listOf(
    "libs:common-contracts",
    "libs:common-valkey",
    "libs:common-traversal",
    "services:control-plane-service",
    "services:fetcher-service",
    "services:parser-service",
    "services:mock-target-server"
).filter { file(it.replace(":", "/")).isDirectory }
    .forEach { include(it) }
