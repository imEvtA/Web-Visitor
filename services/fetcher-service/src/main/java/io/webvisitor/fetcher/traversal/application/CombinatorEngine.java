package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.condition.ConditionEvaluator;
import io.webvisitor.traversal.model.CombinatorSpec;
import io.webvisitor.traversal.model.SortOrder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates Stage 1.5 Layer-1 declarative combinators ({@code NEXT}, {@code FAN_OUT}, {@code PAGINATE},
 * {@code SWITCH}) and Stage 1 legacy {@code transitions}, plus deterministic command reduction precedence:
 * {@code AbortRun > CompleteRun > MarkTerminal/PruneSubtree > PruneFrontier > Enqueue/FanOut/Paginate}.
 */
public class CombinatorEngine {

    public List<TraversalCommand> evaluateCombinators(
            GraphConfig config,
            String fromNodeId,
            Map<String, Object> frameContext,
            Map<String, Object> sharedContext,
            Map<String, Object> transitionData,
            Map<String, Object> meta
    ) {
        List<TraversalCommand> commands = new ArrayList<>();
        ConditionContext ctx = new ConditionContext(transitionData, frameContext, sharedContext, Map.of(), meta);

        // Legacy transitions
        for (GraphConfig.TransitionRule rule : config.outgoingFrom(fromNodeId)) {
            boolean matches = rule.when() != null
                    ? ConditionEvaluator.evaluate(rule.when(), ctx)
                    : rule.matches(transitionData);
            if (matches) {
                commands.add(new TraversalCommand.EnqueueCommand(
                        rule.to(),
                        transitionData != null ? new LinkedHashMap<>(transitionData) : Map.of(),
                        rule.priority(),
                        rule.allowRevisit()
                ));
            }
        }

        // Stage 1.5 combinators
        for (CombinatorSpec comb : config.combinatorsFrom(fromNodeId)) {
            switch (comb) {
                case CombinatorSpec.Next n -> evaluateNext(n, ctx, frameContext, transitionData, commands);
                case CombinatorSpec.FanOut f -> evaluateFanOut(f, config, ctx, frameContext, sharedContext, transitionData, meta, commands);
                case CombinatorSpec.Paginate p -> evaluatePaginate(p, ctx, frameContext, transitionData, commands);
                case CombinatorSpec.Switch s -> evaluateSwitch(s, ctx, frameContext, transitionData, commands);
                case CombinatorSpec.Sequence _ -> {
                }
            }
        }
        return commands;
    }

    public ReducedCommands reduce(List<TraversalCommand> rawCommands) {
        TraversalCommand.AbortRunCommand abort = null;
        TraversalCommand.CompleteRunCommand complete = null;
        TraversalCommand.MarkTerminalCommand markTerminal = null;
        TraversalCommand.PruneSubtreeCommand pruneSubtree = null;
        List<TraversalCommand.SetSharedCommand> sharedUpdates = new ArrayList<>();
        List<TraversalCommand.PruneFrontierCommand> pruneFrontiers = new ArrayList<>();
        List<TraversalCommand> expansions = new ArrayList<>();

        for (TraversalCommand cmd : rawCommands) {
            if (cmd == null) continue;
            switch (cmd) {
                case TraversalCommand.AbortRunCommand a -> {
                    if (abort == null) abort = a;
                }
                case TraversalCommand.CompleteRunCommand c -> {
                    if (complete == null) complete = c;
                }
                case TraversalCommand.MarkTerminalCommand m -> {
                    if (markTerminal == null) markTerminal = m;
                }
                case TraversalCommand.PruneSubtreeCommand p -> {
                    if (pruneSubtree == null) pruneSubtree = p;
                }
                case TraversalCommand.SetSharedCommand s -> sharedUpdates.add(s);
                case TraversalCommand.PruneFrontierCommand pf -> pruneFrontiers.add(pf);
                case TraversalCommand.EnqueueCommand _, TraversalCommand.FanOutCommand _, TraversalCommand.PaginateCommand _ ->
                        expansions.add(cmd);
            }
        }
        if (abort != null) {
            return new ReducedCommands(abort, null, null, null, List.of(), List.of(), List.of());
        }
        if (complete != null) {
            return new ReducedCommands(null, complete, null, null, sharedUpdates, List.of(), List.of());
        }
        if (markTerminal != null || pruneSubtree != null) {
            return new ReducedCommands(null, null, markTerminal, pruneSubtree, sharedUpdates, pruneFrontiers, List.of());
        }
        return new ReducedCommands(null, null, null, null, sharedUpdates, pruneFrontiers, expansions);
    }

    private void evaluateNext(
            CombinatorSpec.Next next,
            ConditionContext ctx,
            Map<String, Object> frame,
            Map<String, Object> transition,
            List<TraversalCommand> out
    ) {
        if (next.when() != null && !ConditionEvaluator.evaluate(next.when(), ctx)) {
            return;
        }
        Map<String, Object> patch = buildEdgePatch(next.contextMap(), next.setVars(), ctx, transition);
        out.add(new TraversalCommand.EnqueueCommand(next.to(), patch, next.priority(), next.allowRevisit()));
    }

    private void evaluateFanOut(
            CombinatorSpec.FanOut fanOut,
            GraphConfig config,
            ConditionContext baseCtx,
            Map<String, Object> frame,
            Map<String, Object> shared,
            Map<String, Object> transition,
            Map<String, Object> meta,
            List<TraversalCommand> out
    ) {
        Object rawItems = resolveFromMapOrPath(transition, fanOut.itemsKey());
        if (!(rawItems instanceof Collection<?> col) || col.isEmpty()) {
            return;
        }
        List<Object> items = new ArrayList<>();
        for (Object item : col) {
            if (fanOut.filter() != null) {
                Map<String, Object> itemMap = item instanceof Map<?, ?> m ? toStringMap(m) : Map.of("value", item);
                ConditionContext itemCtx = new ConditionContext(transition, frame, shared, itemMap, meta);
                if (!ConditionEvaluator.evaluate(fanOut.filter(), itemCtx)) {
                    continue;
                }
            }
            items.add(item);
        }
        if (fanOut.dedupeBy() != null) {
            Set<Object> seen = new LinkedHashSet<>();
            List<Object> deduped = new ArrayList<>(items.size());
            for (Object item : items) {
                Object key = extractField(item, fanOut.dedupeBy());
                if (seen.add(key)) {
                    deduped.add(item);
                }
            }
            items = deduped;
        }
        if (fanOut.sortBy() != null) {
            SortOrder order = fanOut.sortOrder() != null ? fanOut.sortOrder() : SortOrder.ASC;
            Comparator<Object> cmp = (a, b) -> compareValues(extractField(a, fanOut.sortBy()), extractField(b, fanOut.sortBy()));
            if (order == SortOrder.DESC) {
                cmp = cmp.reversed();
            }
            items.sort(cmp);
        }
        int effectiveLimit = config.bounds().maxFanOutPerTask();
        if (fanOut.limit() != null) {
            effectiveLimit = Math.min(effectiveLimit, fanOut.limit());
        }
        if (items.size() > effectiveLimit) {
            items = new ArrayList<>(items.subList(0, effectiveLimit));
        }

        // Expand directly to EnqueueCommands when itemFieldMap / indexVar / priorityKey are used
        boolean needsPerItemPatch = !fanOut.itemFieldMap().isEmpty()
                || fanOut.indexVar() != null
                || fanOut.priorityKey() != null;
        if (!needsPerItemPatch && fanOut.itemVar() != null) {
            out.add(new TraversalCommand.FanOutCommand(
                    fanOut.to(), items, fanOut.itemVar(), effectiveLimit, fanOut.priority(), fanOut.allowRevisit()
            ));
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            Map<String, Object> patch = new LinkedHashMap<>();
            if (fanOut.itemVar() != null) {
                patch.put(fanOut.itemVar(), item);
            }
            if (fanOut.indexVar() != null) {
                patch.put(fanOut.indexVar(), i);
            }
            // Unified wire orientation: {targetVar -> sourceField}
            for (Map.Entry<String, String> mapping : fanOut.itemFieldMap().entrySet()) {
                patch.put(mapping.getKey(), extractField(item, mapping.getValue()));
            }
            Double prio = fanOut.priority();
            if (fanOut.priorityKey() != null) {
                Object pVal = extractField(item, fanOut.priorityKey());
                if (pVal instanceof Number num && Double.isFinite(num.doubleValue())) {
                    prio = num.doubleValue();
                }
            }
            out.add(new TraversalCommand.EnqueueCommand(fanOut.to(), patch, prio, fanOut.allowRevisit()));
        }
    }

    private void evaluatePaginate(
            CombinatorSpec.Paginate p,
            ConditionContext ctx,
            Map<String, Object> frame,
            Map<String, Object> transition,
            List<TraversalCommand> out
    ) {
        if (p.stopWhen() != null && ConditionEvaluator.evaluate(p.stopWhen(), ctx)) {
            return;
        }
        boolean more = p.hasMore() != null
                ? ConditionEvaluator.evaluate(p.hasMore(), ctx)
                : isTruthy(resolveFromMapOrPath(transition, p.hasMoreKey()));
        if (!more) {
            return;
        }
        String hopKey = "_page_hop:" + p.to();
        int currentHop = frame.get(hopKey) instanceof Number n ? n.intValue() : 1;
        if (currentHop >= p.maxPages()) {
            return;
        }

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put(hopKey, currentHop + 1);
        if (p.mode() == CombinatorSpec.PaginateMode.CURSOR) {
            Object nextCursor = resolveFromMapOrPath(transition, p.cursorKey());
            if (nextCursor == null || String.valueOf(nextCursor).isBlank()) {
                return;
            }
            Object prevCursor = frame.get(p.targetVar());
            if (prevCursor != null && String.valueOf(prevCursor).equals(String.valueOf(nextCursor))) {
                return;
            }
            patch.put(p.targetVar(), nextCursor);
        } else {
            Object curVal = frame.get(p.pageVar());
            int curPage = curVal instanceof Number n ? n.intValue() : 1;
            patch.put(p.pageVar(), curPage + p.step());
        }
        out.add(new TraversalCommand.PaginateCommand(p.to(), patch, p.maxPages(), p.priority(), p.allowRevisit()));
    }

    private void evaluateSwitch(
            CombinatorSpec.Switch sw,
            ConditionContext ctx,
            Map<String, Object> frame,
            Map<String, Object> transition,
            List<TraversalCommand> out
    ) {
        for (CombinatorSpec.SwitchBranch branch : sw.branches()) {
            boolean matched = branch.when() == null || ConditionEvaluator.evaluate(branch.when(), ctx);
            if (!matched) {
                continue;
            }
            switch (branch.action()) {
                case ROUTE -> {
                    Map<String, Object> patch = buildEdgePatch(branch.contextMap(), branch.setVars(), ctx, transition);
                    out.add(new TraversalCommand.EnqueueCommand(branch.to(), patch, branch.priority(), branch.allowRevisit()));
                }
                case PRUNE_SUBTREE -> out.add(new TraversalCommand.PruneSubtreeCommand("SWITCH_PRUNE"));
                case COMPLETE_RUN -> out.add(new TraversalCommand.CompleteRunCommand("SWITCH_COMPLETE"));
            }
            return; // Exclusive first matching branch
        }
    }

    private static Map<String, Object> buildEdgePatch(
            Map<String, String> contextMap,
            Map<String, Object> setVars,
            ConditionContext ctx,
            Map<String, Object> transition
    ) {
        Map<String, Object> patch = new LinkedHashMap<>();
        // Unified wire orientation: {targetVar -> sourcePath}
        for (Map.Entry<String, String> mapping : contextMap.entrySet()) {
            String targetVar = mapping.getKey();
            String sourcePath = mapping.getValue();
            Object resolved = resolveDotPath(ctx, transition, sourcePath);
            patch.put(targetVar, resolved);
        }
        if (setVars != null && !setVars.isEmpty()) {
            patch.putAll(setVars);
        }
        return patch;
    }

    private static Object resolveDotPath(ConditionContext ctx, Map<String, Object> transition, String sourcePath) {
        if (sourcePath.startsWith("transition.")) {
            return resolveFromMapOrPath(ctx.transition(), sourcePath.substring("transition.".length()));
        }
        if (sourcePath.startsWith("frame.")) {
            return resolveFromMapOrPath(ctx.frame(), sourcePath.substring("frame.".length()));
        }
        if (sourcePath.startsWith("shared.")) {
            return resolveFromMapOrPath(ctx.shared(), sourcePath.substring("shared.".length()));
        }
        if (sourcePath.startsWith("item.")) {
            return extractField(ctx.item(), sourcePath.substring("item.".length()));
        }
        if (sourcePath.startsWith("meta.")) {
            return resolveFromMapOrPath(ctx.meta(), sourcePath.substring("meta.".length()));
        }
        return resolveFromMapOrPath(transition, sourcePath);
    }

    private static Object resolveFromMapOrPath(Map<String, Object> root, String path) {
        if (root == null || path == null) {
            return null;
        }
        if (root.containsKey(path)) {
            return root.get(path);
        }
        return extractField(root, path);
    }

    private static Object extractField(Object item, String fieldPath) {
        if (item == null || fieldPath == null || fieldPath.isBlank()) {
            return null;
        }
        String normalized = fieldPath.startsWith("item.") ? fieldPath.substring(5) : fieldPath;
        Object cur = item;
        for (String seg : normalized.split("\\.")) {
            if (cur instanceof Map<?, ?> map) {
                cur = map.get(seg);
            } else {
                return null;
            }
            if (cur == null) {
                return null;
            }
        }
        return cur;
    }

    private static Map<String, Object> toStringMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static boolean isTruthy(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof String s) return !s.isBlank() && !"false".equalsIgnoreCase(s);
        if (val instanceof Number n) return n.doubleValue() != 0.0;
        return true;
    }

    private static int compareValues(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        if (a instanceof Number na && b instanceof Number nb) {
            return Double.compare(na.doubleValue(), nb.doubleValue());
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    public record ReducedCommands(
            TraversalCommand.AbortRunCommand abortRun,
            TraversalCommand.CompleteRunCommand completeRun,
            TraversalCommand.MarkTerminalCommand markTerminal,
            TraversalCommand.PruneSubtreeCommand pruneSubtree,
            List<TraversalCommand.SetSharedCommand> sharedUpdates,
            List<TraversalCommand.PruneFrontierCommand> pruneFrontiers,
            List<TraversalCommand> expansions
    ) {
    }
}
