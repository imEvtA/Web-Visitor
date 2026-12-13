package io.webvisitor.contracts.enums;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum DeliveryMode {
    @JsonProperty("inline")
    INLINE,
    @JsonProperty("reference")
    REFERENCE
}
