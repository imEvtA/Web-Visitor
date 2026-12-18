package io.webvisitor.traversal.condition;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * Deterministic evaluator for Stage 1.5 {@link Condition} expressions against {@link ConditionContext}.
 */
public final class ConditionEvaluator {

    private ConditionEvaluator() {
    }

    public static boolean evaluate(Condition condition, ConditionContext ctx) {
        Objects.requireNonNull(condition, "condition must not be null");
        Objects.requireNonNull(ctx, "ctx must not be null");
        return switch (condition) {
            case Condition.All all -> all.conditions().stream().allMatch(c -> evaluate(c, ctx));
            case Condition.Any any -> any.conditions().stream().anyMatch(c -> evaluate(c, ctx));
            case Condition.Not not -> !evaluate(not.condition(), ctx);
            case Condition.Comparison cmp -> evaluateComparison(cmp, ctx);
        };
    }

    public static Object resolvePath(String path, ConditionContext ctx) {
        Objects.requireNonNull(ctx, "ctx must not be null");
        Condition.validatePath(path);
        int dot = path.indexOf('.');
        String rootName = dot >= 0 ? path.substring(0, dot) : path;
        Object current = switch (rootName) {
            case "transition" -> ctx.transition();
            case "frame" -> ctx.frame();
            case "shared" -> ctx.shared();
            case "item" -> ctx.item();
            case "meta" -> ctx.meta();
            default -> throw new IllegalArgumentException("Unsupported condition root: " + rootName);
        };
        if (dot < 0) {
            return current;
        }
        String[] segments = path.substring(dot + 1).split("\\.");
        for (String segment : segments) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(segment);
            } else if (current instanceof List<?> list) {
                int idx;
                try {
                    idx = Integer.parseInt(segment);
                } catch (NumberFormatException ex) {
                    return null;
                }
                current = (idx >= 0 && idx < list.size()) ? list.get(idx) : null;
            } else {
                return null;
            }
        }
        return current;
    }

    private static boolean evaluateComparison(Condition.Comparison cmp, ConditionContext ctx) {
        Object actual = resolvePath(cmp.path(), ctx);
        return switch (cmp.op()) {
            case EQ -> valuesEqual(actual, cmp.value());
            case NE -> !valuesEqual(actual, cmp.value());
            case GT -> {
                OptionalInt c = compareValues(actual, cmp.value());
                yield c.isPresent() && c.getAsInt() > 0;
            }
            case GTE -> {
                OptionalInt c = compareValues(actual, cmp.value());
                yield c.isPresent() && c.getAsInt() >= 0;
            }
            case LT -> {
                OptionalInt c = compareValues(actual, cmp.value());
                yield c.isPresent() && c.getAsInt() < 0;
            }
            case LTE -> {
                OptionalInt c = compareValues(actual, cmp.value());
                yield c.isPresent() && c.getAsInt() <= 0;
            }
            case IN -> inCollection(actual, (Collection<?>) cmp.value());
            case NOT_IN -> !inCollection(actual, (Collection<?>) cmp.value());
            case CONTAINS -> evaluateContains(actual, cmp.value());
            case STARTS_WITH -> actual instanceof String a && cmp.value() instanceof String p && a.startsWith(p);
            case ENDS_WITH -> actual instanceof String a && cmp.value() instanceof String s && a.endsWith(s);
            case REGEX -> actual instanceof String a && cmp.compiledRegex().matcher(a).matches();
            case EXISTS -> actual != null;
            case NOT_EXISTS -> actual == null;
            case IS_EMPTY -> isEmptyValue(actual);
            case NOT_EMPTY -> !isEmptyValue(actual);
        };
    }

    private static boolean inCollection(Object actual, Collection<?> allowed) {
        for (Object candidate : allowed) {
            if (valuesEqual(actual, candidate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean evaluateContains(Object actual, Object expected) {
        if (actual instanceof String s) {
            return expected instanceof String needle && s.contains(needle);
        }
        if (actual instanceof Collection<?> col) {
            for (Object item : col) {
                if (valuesEqual(item, expected)) {
                    return true;
                }
            }
            return false;
        }
        if (actual instanceof Map<?, ?> map && expected != null) {
            return safeMapContainsKey(map, expected) || safeMapContainsKey(map, String.valueOf(expected));
        }
        return false;
    }

    private static boolean safeMapContainsKey(Map<?, ?> map, Object key) {
        try {
            return map.containsKey(key);
        } catch (ClassCastException | NullPointerException ex) {
            return false;
        }
    }

    private static boolean isEmptyValue(Object value) {
        return switch (value) {
            case null -> true;
            case String s -> s.isEmpty();
            case Collection<?> c -> c.isEmpty();
            case Map<?, ?> m -> m.isEmpty();
            default -> false;
        };
    }

    private static OptionalInt compareValues(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return OptionalInt.empty();
        }
        if (actual instanceof Number aNum && expected instanceof Number bNum) {
            BigDecimal aDec = toBigDecimal(aNum);
            BigDecimal bDec = toBigDecimal(bNum);
            if (aDec == null || bDec == null) {
                return OptionalInt.empty();
            }
            return OptionalInt.of(Integer.signum(aDec.compareTo(bDec)));
        }
        if (actual instanceof String aStr && expected instanceof String bStr) {
            return OptionalInt.of(aStr.compareTo(bStr));
        }
        return OptionalInt.empty();
    }

    public static boolean valuesEqual(Object a, Object b) {
        if (isNaN(a) || isNaN(b)) {
            return false;
        }
        if (isInfinite(a) && isInfinite(b)) {
            return Double.compare(infiniteAsDouble(a), infiniteAsDouble(b)) == 0;
        }
        if (Objects.equals(a, b)) {
            return true;
        }
        if (a instanceof Number aNum && b instanceof Number bNum) {
            BigDecimal aDec = toBigDecimal(aNum);
            BigDecimal bDec = toBigDecimal(bNum);
            return aDec != null && bDec != null && aDec.compareTo(bDec) == 0;
        }
        return false;
    }

    private static boolean isNaN(Object v) {
        return (v instanceof Double d && Double.isNaN(d))
                || (v instanceof Float f && Float.isNaN(f));
    }

    private static boolean isInfinite(Object v) {
        return (v instanceof Double d && Double.isInfinite(d))
                || (v instanceof Float f && Float.isInfinite(f));
    }

    private static double infiniteAsDouble(Object v) {
        return v instanceof Double d ? d : ((Float) v).doubleValue();
    }

    private static BigDecimal toBigDecimal(Number number) {
        if (number instanceof BigDecimal bd) {
            return bd;
        }
        if (number instanceof java.math.BigInteger bi) {
            return new BigDecimal(bi);
        }
        if (number instanceof Double d && !Double.isFinite(d)) {
            return null;
        }
        if (number instanceof Float f && !Float.isFinite(f)) {
            return null;
        }
        try {
            return new BigDecimal(number.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
