package io.webvisitor.traversal.model;

import io.webvisitor.traversal.condition.Condition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Layer-1 declarative traversal combinators ({@code NEXT}, {@code FAN_OUT}, {@code PAGINATE}, {@code SEQUENCE}, {@code SWITCH}).
 */
public sealed interface CombinatorSpec
        permits CombinatorSpec.Next,
        CombinatorSpec.FanOut,
        CombinatorSpec.Paginate,
        CombinatorSpec.Sequence,
        CombinatorSpec.Switch {

    String type();

    Map<String, Object> toMap();

    enum PaginateMode {
        CURSOR,
        PAGE_NUMBER
    }

    enum SwitchAction {
        ROUTE,
        PRUNE_SUBTREE,
        COMPLETE_RUN
    }

    /**
     * Transition edge mapping frame variables.
     *
     * @param contextMap wire orientation {@code {targetVar -> sourcePath}}
     */
    record Next(
            String from,
            String to,
            Condition when,
            Map<String, String> contextMap,
            Map<String, Object> setVars,
            Double priority,
            boolean allowRevisit,
            boolean passthroughTransition
    ) implements CombinatorSpec {

        public Next(
                String from,
                String to,
                Condition when,
                Map<String, String> contextMap,
                Map<String, Object> setVars,
                Double priority,
                boolean allowRevisit
        ) {
            this(from, to, when, contextMap, setVars, priority, allowRevisit, false);
        }

        public Next {
            SpecParsers.requireIdentifier(from, "NEXT.from");
            SpecParsers.requireIdentifier(to, "NEXT.to");
            contextMap = SpecParsers.copyNonBlankStringMap(contextMap, "NEXT.context_map");
            setVars = SpecParsers.copyStringMapAllowNullValues(setVars, "NEXT.set_vars");
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("NEXT.priority must be finite");
            }
        }

        @Override
        public String type() {
            return "NEXT";
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", type());
            out.put("from", from);
            out.put("to", to);
            if (when != null) {
                out.put("when", when.toMap());
            }
            if (!contextMap.isEmpty()) {
                out.put("context_map", contextMap);
            }
            if (!setVars.isEmpty()) {
                out.put("set_vars", setVars);
            }
            if (priority != null) {
                out.put("priority", priority);
            }
            if (allowRevisit) {
                out.put("allow_revisit", true);
            }
            return Map.copyOf(out);
        }
    }

    /**
     * Fan-out expansion over an extracted item array.
     *
     * @param itemFieldMap wire orientation {@code {targetVar -> sourceField}} (matching {@code context_map})
     */
    record FanOut(
            String from,
            String to,
            String itemsKey,
            String itemVar,
            String indexVar,
            Map<String, String> itemFieldMap,
            Condition filter,
            String dedupeBy,
            String sortBy,
            SortOrder sortOrder,
            Integer limit,
            Double priority,
            String priorityKey,
            boolean allowRevisit
    ) implements CombinatorSpec {

        public FanOut {
            SpecParsers.requireIdentifier(from, "FAN_OUT.from");
            SpecParsers.requireIdentifier(to, "FAN_OUT.to");
            SpecParsers.requireNonBlankString(itemsKey, "FAN_OUT.items_key");
            if (itemVar != null) {
                SpecParsers.requireNonBlankString(itemVar, "FAN_OUT.item_var");
            }
            if (indexVar != null) {
                SpecParsers.requireNonBlankString(indexVar, "FAN_OUT.index_var");
            }
            itemFieldMap = SpecParsers.copyNonBlankStringMap(itemFieldMap, "FAN_OUT.item_field_map");
            if (itemVar == null && itemFieldMap.isEmpty()) {
                throw new IllegalArgumentException("FAN_OUT requires item_var or item_field_map");
            }
            if (dedupeBy != null) {
                SpecParsers.requireNonBlankString(dedupeBy, "FAN_OUT.dedupe_by");
            }
            if (sortBy != null) {
                SpecParsers.requireNonBlankString(sortBy, "FAN_OUT.sort_by");
            }
            if (sortOrder != null && sortBy == null) {
                throw new IllegalArgumentException("FAN_OUT.sort_order requires FAN_OUT.sort_by");
            }
            if (limit != null && limit < 1) {
                throw new IllegalArgumentException("FAN_OUT.limit must be >= 1, got: " + limit);
            }
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("FAN_OUT.priority must be finite");
            }
            if (priorityKey != null) {
                SpecParsers.requireNonBlankString(priorityKey, "FAN_OUT.priority_key");
            }
            if (priority != null && priorityKey != null) {
                throw new IllegalArgumentException("FAN_OUT cannot specify both priority and priority_key");
            }
        }

        @Override
        public String type() {
            return "FAN_OUT";
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", type());
            out.put("from", from);
            out.put("to", to);
            out.put("items_key", itemsKey);
            if (itemVar != null) {
                out.put("item_var", itemVar);
            }
            if (indexVar != null) {
                out.put("index_var", indexVar);
            }
            if (!itemFieldMap.isEmpty()) {
                out.put("item_field_map", itemFieldMap);
            }
            if (filter != null) {
                out.put("filter", filter.toMap());
            }
            if (dedupeBy != null) {
                out.put("dedupe_by", dedupeBy);
            }
            if (sortBy != null) {
                out.put("sort_by", sortBy);
            }
            if (sortOrder != null) {
                out.put("sort_order", sortOrder.wireValue());
            }
            if (limit != null) {
                out.put("limit", limit);
            }
            if (priority != null) {
                out.put("priority", priority);
            }
            if (priorityKey != null) {
                out.put("priority_key", priorityKey);
            }
            if (allowRevisit) {
                out.put("allow_revisit", true);
            }
            return Map.copyOf(out);
        }
    }

    record Paginate(
            String from,
            String to,
            PaginateMode mode,
            String cursorKey,
            String targetVar,
            String pageVar,
            int step,
            Condition hasMore,
            String hasMoreKey,
            Condition stopWhen,
            int maxPages,
            Double priority,
            boolean allowRevisit
    ) implements CombinatorSpec {

        public Paginate {
            SpecParsers.requireIdentifier(from, "PAGINATE.from");
            to = to != null ? to : from;
            SpecParsers.requireIdentifier(to, "PAGINATE.to");
            Objects.requireNonNull(mode, "PAGINATE.mode must not be null");
            if (mode == PaginateMode.CURSOR) {
                SpecParsers.requireNonBlankString(cursorKey, "PAGINATE.cursor_key");
                SpecParsers.requireNonBlankString(targetVar, "PAGINATE.target_var");
                if (pageVar != null) {
                    throw new IllegalArgumentException("PAGINATE mode=CURSOR must not specify page_var");
                }
            } else {
                SpecParsers.requireNonBlankString(pageVar, "PAGINATE.page_var");
                if (step < 1) {
                    throw new IllegalArgumentException("PAGINATE.step must be >= 1, got: " + step);
                }
                if (cursorKey != null || targetVar != null) {
                    throw new IllegalArgumentException(
                            "PAGINATE mode=PAGE_NUMBER must not specify cursor_key or target_var"
                    );
                }
            }
            if (hasMoreKey != null) {
                SpecParsers.requireNonBlankString(hasMoreKey, "PAGINATE.has_more_key");
            }
            if (hasMore == null && hasMoreKey == null) {
                throw new IllegalArgumentException("PAGINATE requires has_more or has_more_key");
            }
            if (maxPages < 1) {
                throw new IllegalArgumentException("PAGINATE.max_pages must be >= 1, got: " + maxPages);
            }
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("PAGINATE.priority must be finite");
            }
        }

        @Override
        public String type() {
            return "PAGINATE";
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", type());
            out.put("from", from);
            out.put("to", to);
            out.put("mode", mode.name());
            if (cursorKey != null) {
                out.put("cursor_key", cursorKey);
            }
            if (targetVar != null) {
                out.put("target_var", targetVar);
            }
            if (pageVar != null) {
                out.put("page_var", pageVar);
            }
            if (mode == PaginateMode.PAGE_NUMBER) {
                out.put("step", step);
            }
            if (hasMore != null) {
                out.put("has_more", hasMore.toMap());
            }
            if (hasMoreKey != null) {
                out.put("has_more_key", hasMoreKey);
            }
            if (stopWhen != null) {
                out.put("stop_when", stopWhen.toMap());
            }
            out.put("max_pages", maxPages);
            if (priority != null) {
                out.put("priority", priority);
            }
            if (allowRevisit) {
                out.put("allow_revisit", true);
            }
            return Map.copyOf(out);
        }
    }

    /**
     * Step in a {@link Sequence} combinator.
     *
     * @param contextMap wire orientation {@code {targetVar -> sourcePath}}
     */
    record SequenceStep(
            String nodeId,
            Condition when,
            Map<String, String> contextMap,
            Map<String, Object> setVars,
            Double priority,
            boolean allowRevisit
    ) {
        public SequenceStep {
            SpecParsers.requireIdentifier(nodeId, "SEQUENCE.step.node_id");
            contextMap = SpecParsers.copyNonBlankStringMap(contextMap, "SEQUENCE.step.context_map");
            setVars = SpecParsers.copyStringMapAllowNullValues(setVars, "SEQUENCE.step.set_vars");
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("SEQUENCE.step.priority must be finite");
            }
        }

        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("node_id", nodeId);
            if (when != null) {
                out.put("when", when.toMap());
            }
            if (!contextMap.isEmpty()) {
                out.put("context_map", contextMap);
            }
            if (!setVars.isEmpty()) {
                out.put("set_vars", setVars);
            }
            if (priority != null) {
                out.put("priority", priority);
            }
            if (allowRevisit) {
                out.put("allow_revisit", true);
            }
            return Map.copyOf(out);
        }
    }

    record Sequence(List<SequenceStep> steps) implements CombinatorSpec {
        public Sequence {
            if (steps == null || steps.size() < 2) {
                throw new IllegalArgumentException("SEQUENCE requires at least 2 steps");
            }
            steps = List.copyOf(steps);
        }

        @Override
        public String type() {
            return "SEQUENCE";
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of(
                    "type", type(),
                    "steps", steps.stream().map(SequenceStep::toMap).toList()
            );
        }
    }

    /**
     * Branch in a {@link Switch} combinator.
     *
     * @param contextMap wire orientation {@code {targetVar -> sourcePath}}
     */
    record SwitchBranch(
            Condition when,
            SwitchAction action,
            String to,
            Map<String, String> contextMap,
            Map<String, Object> setVars,
            Double priority,
            boolean allowRevisit
    ) {
        public SwitchBranch {
            Objects.requireNonNull(action, "SWITCH.branch.action must not be null");
            contextMap = SpecParsers.copyNonBlankStringMap(contextMap, "SWITCH.branch.context_map");
            setVars = SpecParsers.copyStringMapAllowNullValues(setVars, "SWITCH.branch.set_vars");
            if (action == SwitchAction.ROUTE) {
                SpecParsers.requireIdentifier(to, "SWITCH.branch.to");
            } else {
                if (to != null) {
                    throw new IllegalArgumentException("SWITCH.branch.to must be null when action=" + action);
                }
                if (!contextMap.isEmpty() || !setVars.isEmpty() || priority != null || allowRevisit) {
                    throw new IllegalArgumentException(
                            "SWITCH branch with action=" + action
                                    + " must not specify context_map, set_vars, priority, or allow_revisit=true"
                    );
                }
            }
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("SWITCH.branch.priority must be finite");
            }
        }

        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            if (when != null) {
                out.put("when", when.toMap());
            }
            out.put("action", action.name());
            if (to != null) {
                out.put("to", to);
            }
            if (!contextMap.isEmpty()) {
                out.put("context_map", contextMap);
            }
            if (!setVars.isEmpty()) {
                out.put("set_vars", setVars);
            }
            if (priority != null) {
                out.put("priority", priority);
            }
            if (allowRevisit) {
                out.put("allow_revisit", true);
            }
            return Map.copyOf(out);
        }
    }

    record Switch(String from, List<SwitchBranch> branches) implements CombinatorSpec {
        public Switch {
            SpecParsers.requireIdentifier(from, "SWITCH.from");
            if (branches == null || branches.isEmpty()) {
                throw new IllegalArgumentException("SWITCH requires at least 1 branch");
            }
            branches = List.copyOf(branches);
            boolean seenDefault = false;
            for (SwitchBranch branch : branches) {
                if (seenDefault) {
                    throw new IllegalArgumentException(
                            "SWITCH branch cannot appear after an unconditional default branch"
                    );
                }
                if (branch.when() == null) {
                    seenDefault = true;
                }
            }
        }

        @Override
        public String type() {
            return "SWITCH";
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of(
                    "type", type(),
                    "from", from,
                    "branches", branches.stream().map(SwitchBranch::toMap).toList()
            );
        }
    }
}
