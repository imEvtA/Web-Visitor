rootProject.name = "web-visitor"

include(
    "libs:common-contracts",
    "libs:common-valkey",
    "services:control-plane-service",
    "services:fetcher-service",
    "services:parser-service",
    "services:mock-target-server"
)
