package io.webvisitor.contracts.enums;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum EmitMode {
    @JsonProperty("single")
    SINGLE,
    @JsonProperty("split_array")
    SPLIT_ARRAY
}
