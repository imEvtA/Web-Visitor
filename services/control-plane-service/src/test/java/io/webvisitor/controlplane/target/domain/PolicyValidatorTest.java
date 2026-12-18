package io.webvisitor.controlplane.target.domain;

import io.webvisitor.controlplane.common.PolicyValidationException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PolicyValidatorTest {

    private final PolicyValidator validator = new PolicyValidator();

    @Test
    void acceptsValidPolicies() {
        assertDoesNotThrow(() -> validator.validate(
                Map.of(
                        "validation_mode", "async",
                        "emit_mode", "split_array",
                        "compression", "lz4",
                        "delivery_mode", "inline",
                        "dedup", true,
                        "interval_ms", 1000,
                        "run_timeout_ms", 15000
                ),
                Map.of("type", "object", "required", List.of("sector"))
        ));
        assertDoesNotThrow(() -> validator.validate(
                Map.of(
                        "validation_mode", "sync",
                        "fallback", "sync_retry",
                        "deploy_mode", "shadow",
                        "approval_mode", "manual_approval",
                        "approval_order", "shadow_then_approve",
                        "healing", true
                ),
                Map.of("type", "object")
        ));
        assertDoesNotThrow(() -> validator.validate(
                Map.of(
                        "healing", true,
                        "metrics_rules", Map.of("min_items", 1)
                ),
                Map.of()
        ));
        assertDoesNotThrow(() -> validator.validate(
                Map.of(
                        "healing", true,
                        "metrics_rules", List.of("non_empty"),
                        "interval_ms", BigInteger.valueOf(Long.MAX_VALUE),
                        "run_timeout_ms", (short) 500,
                        "max_concurrency", 8,
                        "task_timeout_ms", 500
                ),
                Map.of()
        ));
    }

    @Test
    void rejectsIncompatibleOptionCombinationsAndBypasses() {
        // Rule 1: async + sync_retry (explicit and omitted default async)
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("validation_mode", "async", "fallback", "sync_retry"),
                Map.of("type", "object")
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("fallback", "sync_retry"),
                Map.of("type", "object")
        ));

        // Rule 2: shadow/canary + manual_approval requires shadow_then_approve
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("deploy_mode", "canary", "approval_mode", "manual_approval"),
                Map.of("type", "object")
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("deploy_mode", "shadow", "approval_mode", "manual_approval"),
                Map.of("type", "object")
        ));

        // Rule 3: dedup + stateful_heartbeat
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("dedup", true, "target_type", "stateful_heartbeat"),
                Map.of("type", "object")
        ));

        // Rule 4: healing without output_schema or non-empty metrics_rules
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", Map.of()),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", List.of()),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", "   "),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", false),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", 0),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("healing", true, "metrics_rules", true),
                Map.of()
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("metrics_rules", 0),
                Map.of("type", "object")
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("metrics_rules", true),
                Map.of("type", "object")
        ));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("metrics_rules", "   "),
                Map.of("type", "object")
        ));
    }

    @Test
    void rejectsInvalidEnumValuesAndWrongTypes() {
        assertThrows(PolicyValidationException.class, () -> validator.validate(null, Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of(), null));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("validation_mode", "fast"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("emit_mode", "batch"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("compression", "gzip"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("delivery_mode", "s3"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("dedup", "true"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("healing", "true"), Map.of("type", "object")));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("healing", 1), Map.of("type", "object")));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", 0), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("run_timeout_ms", -5), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", 1.5), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("run_timeout_ms", 1e30), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", 1.5f), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", BigDecimal.valueOf(100)), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", BigInteger.valueOf(-1)), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("interval_ms", BigInteger.ZERO), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("run_timeout_ms", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)),
                Map.of()
        ));
        // Stage 1.5 policy options: max_concurrency (1..64) and task_timeout_ms (>= 500, <= run_timeout_ms)
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("max_concurrency", 0), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("max_concurrency", 65), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("max_concurrency", 2.5), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("max_concurrency", "4"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("task_timeout_ms", 499), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(Map.of("task_timeout_ms", "1000"), Map.of()));
        assertThrows(PolicyValidationException.class, () -> validator.validate(
                Map.of("run_timeout_ms", 3000, "task_timeout_ms", 4000),
                Map.of()
        ));
    }
}
