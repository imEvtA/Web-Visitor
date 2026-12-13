package io.webvisitor.contracts.enums;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum ParseSource {
    @JsonProperty("vm")
    VM,
    @JsonProperty("ml_fallback")
    ML_FALLBACK
}
