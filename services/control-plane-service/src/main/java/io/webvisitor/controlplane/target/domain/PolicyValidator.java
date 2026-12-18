package io.webvisitor.controlplane.target.domain;

import io.webvisitor.controlplane.common.PolicyValidationException;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * Validates target policy options and rejects incompatible combinations defined in {@code docs/architecture.md}.
 */
@Component
public class PolicyValidator {

    private static final Set<String> VALIDATION_MODES = Set.of("async", "sync");
    private static final Set<String> EMIT_MODES = Set.of("single", "split_array");
    private static final Set<String> COMPRESSION_MODES = Set.of("none", "lz4", "zstd");
    private static final Set<String> DELIVERY_MODES = Set.of("inline", "reference");
    private static final Set<String> FALLBACK_MODES = Set.of("none", "sync_retry", "ml_fallback");
    private static final Set<String> DEPLOY_MODES = Set.of("immediate", "shadow", "canary");
    private static final Set<String> APPROVAL_MODES = Set.of("auto", "manual_approval");
    private static final Set<String> APPROVAL_ORDERS = Set.of("shadow_then_approve");
    private static final Set<String> TARGET_TYPES = Set.of("standard", "stateful_heartbeat");

    public void validate(Map<String, Object> policy, Map<String, Object> outputSchema) {
        if (policy == null) {
            throw new PolicyValidationException("policy must not be null");
        }
        if (outputSchema == null) {
            throw new PolicyValidationException("output_schema must not be null");
        }

        validateAllowedEnum(policy, "validation_mode", VALIDATION_MODES);
        validateAllowedEnum(policy, "emit_mode", EMIT_MODES);
        validateAllowedEnum(policy, "compression", COMPRESSION_MODES);
        validateAllowedEnum(policy, "delivery_mode", DELIVERY_MODES);
        validateAllowedEnum(policy, "fallback", FALLBACK_MODES);
        validateAllowedEnum(policy, "deploy_mode", DEPLOY_MODES);
        validateAllowedEnum(policy, "approval_mode", APPROVAL_MODES);
        validateAllowedEnum(policy, "approval_order", APPROVAL_ORDERS);
        validateAllowedEnum(policy, "target_type", TARGET_TYPES);
        validateOptionalPositiveIntegral(policy, "interval_ms", 1L, Long.MAX_VALUE);
        Long runTimeoutMs = validateOptionalPositiveIntegral(policy, "run_timeout_ms", 1L, Long.MAX_VALUE);
        validateOptionalPositiveIntegral(policy, "max_concurrency", 1L, 64L);
        Long taskTimeoutMs = validateOptionalPositiveIntegral(policy, "task_timeout_ms", 500L, Long.MAX_VALUE);
        if (taskTimeoutMs != null && runTimeoutMs != null && taskTimeoutMs > runTimeoutMs) {
            throw new PolicyValidationException(
                    "Incompatible options: task_timeout_ms (" + taskTimeoutMs
                            + ") cannot exceed run_timeout_ms (" + runTimeoutMs + ")"
            );
        }

        boolean dedup = requireOptionalBoolean(policy, "dedup");
        boolean healing = requireOptionalBoolean(policy, "healing");
        boolean hasMetricsRules = hasValidNonEmptyMetricsRules(policy);

        // Omitted validation_mode defaults to 'async' at runtime (RestControlPlaneClient), so Rule 1 must check effective mode.
        String validationMode = asString(policy.get("validation_mode"));
        String effectiveValidationMode = validationMode != null ? validationMode : "async";
        String fallback = asString(policy.get("fallback"));
        if ("async".equals(effectiveValidationMode) && "sync_retry".equals(fallback)) {
            throw new PolicyValidationException(
                    "Incompatible options: validation_mode 'async' cannot be combined with fallback 'sync_retry'"
            );
        }

        String deployMode = asString(policy.get("deploy_mode"));
        String approvalMode = asString(policy.get("approval_mode"));
        String approvalOrder = asString(policy.get("approval_order"));
        if (("canary".equals(deployMode) || "shadow".equals(deployMode))
                && "manual_approval".equals(approvalMode)
                && !"shadow_then_approve".equals(approvalOrder)) {
            throw new PolicyValidationException(
                    "Incompatible options: deploy_mode '" + deployMode
                            + "' with approval_mode 'manual_approval' requires approval_order 'shadow_then_approve'"
            );
        }

        String targetType = asString(policy.get("target_type"));
        if (dedup && "stateful_heartbeat".equals(targetType)) {
            throw new PolicyValidationException(
                    "Incompatible options: dedup cannot be enabled for target_type 'stateful_heartbeat'"
            );
        }

        if (healing && outputSchema.isEmpty() && !hasMetricsRules) {
            throw new PolicyValidationException(
                    "Incompatible options: healing cannot be enabled without output_schema or metrics_rules"
            );
        }
    }

    private static void validateAllowedEnum(Map<String, Object> policy, String key, Set<String> allowed) {
        Object raw = policy.get(key);
        if (raw == null) {
            return;
        }
        if (!(raw instanceof String value) || !allowed.contains(value)) {
            throw new PolicyValidationException(
                    "Invalid value for '" + key + "': " + raw + " (allowed: " + allowed + ")"
            );
        }
    }

    private static boolean requireOptionalBoolean(Map<String, Object> policy, String key) {
        Object raw = policy.get(key);
        if (raw == null) {
            return false;
        }
        if (!(raw instanceof Boolean b)) {
            throw new PolicyValidationException("Invalid value for '" + key + "': expected boolean, got " + raw);
        }
        return b;
    }

    private static Long validateOptionalPositiveIntegral(Map<String, Object> policy, String key, long min, long max) {
        Object raw = policy.get(key);
        if (raw == null) {
            return null;
        }
        Long value = switch (raw) {
            case Byte b -> b.longValue();
            case Short s -> s.longValue();
            case Integer i -> i.longValue();
            case Long l -> l;
            case BigInteger bi -> {
                if (bi.compareTo(BigInteger.valueOf(min)) < 0 || bi.compareTo(BigInteger.valueOf(max)) > 0) {
                    yield null;
                }
                yield bi.longValueExact();
            }
            default -> null;
        };
        if (value == null || value < min || value > max) {
            throw new PolicyValidationException(
                    "Invalid value for '" + key + "': expected integer in [" + min + ", " + max + "], got " + raw
            );
        }
        return value;
    }

    private static String asString(Object value) {
        return value instanceof String str ? str : null;
    }

    private static boolean hasValidNonEmptyMetricsRules(Map<String, Object> policy) {
        Object raw = policy.get("metrics_rules");
        if (raw == null) {
            return false;
        }
        return switch (raw) {
            case Map<?, ?> map -> !map.isEmpty();
            case Collection<?> col -> !col.isEmpty();
            default -> throw new PolicyValidationException(
                    "Invalid value for 'metrics_rules': expected object or array, got " + raw
            );
        };
    }
}
