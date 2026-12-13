package io.webvisitor.contracts.enums;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum ValidationMode {
    @JsonProperty("async")
    ASYNC,
    @JsonProperty("sync")
    SYNC
}
