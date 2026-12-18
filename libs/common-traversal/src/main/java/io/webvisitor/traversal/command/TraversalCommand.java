package io.webvisitor.traversal.command;

import io.webvisitor.traversal.model.SpecParsers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Typed core commands produced by Stage 1.5 combinators or GraalJS {@code navigate(ctx, tools)} scripts
 * and subsequently enforced by core {@code TerminalRule -> VisitGuard -> VisitedPolicy -> TraversalBounds}.
 */
public sealed interface TraversalCommand
        permits TraversalCommand.EnqueueCommand,
        TraversalCommand.FanOutCommand,
        TraversalCommand.PaginateCommand,
        TraversalCommand.SetSharedCommand,
        TraversalCommand.MarkTerminalCommand,
        TraversalCommand.PruneSubtreeCommand,
        TraversalCommand.PruneFrontierCommand,
        TraversalCommand.CompleteRunCommand,
        TraversalCommand.AbortRunCommand {

    record EnqueueCommand(
            String nodeId,
            Map<String, Object> framePatch,
            Double priority,
            boolean allowRevisit
    ) implements TraversalCommand {
        public EnqueueCommand {
            SpecParsers.requireIdentifier(nodeId, "EnqueueCommand.nodeId");
            framePatch = SpecParsers.copyStringMapAllowNullValues(framePatch, "EnqueueCommand.framePatch");
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("EnqueueCommand.priority must be finite");
            }
        }
    }

    record FanOutCommand(
            String nodeId,
            List<Object> items,
            String itemVar,
            Integer limit,
            Double priority,
            boolean allowRevisit
    ) implements TraversalCommand {
        public FanOutCommand {
            SpecParsers.requireIdentifier(nodeId, "FanOutCommand.nodeId");
            SpecParsers.requireNonBlankString(itemVar, "FanOutCommand.itemVar");
            items = items != null ? Collections.unmodifiableList(new ArrayList<>(items)) : List.of();
            if (limit != null && limit < 1) {
                throw new IllegalArgumentException("FanOutCommand.limit must be >= 1, got: " + limit);
            }
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("FanOutCommand.priority must be finite");
            }
        }
    }

    record PaginateCommand(
            String nodeId,
            Map<String, Object> framePatch,
            int maxPages,
            Double priority,
            boolean allowRevisit
    ) implements TraversalCommand {
        public PaginateCommand {
            SpecParsers.requireIdentifier(nodeId, "PaginateCommand.nodeId");
            framePatch = SpecParsers.copyStringMapAllowNullValues(framePatch, "PaginateCommand.framePatch");
            if (maxPages < 1) {
                throw new IllegalArgumentException("PaginateCommand.maxPages must be >= 1, got: " + maxPages);
            }
            if (priority != null && !Double.isFinite(priority)) {
                throw new IllegalArgumentException("PaginateCommand.priority must be finite");
            }
        }
    }

    record SetSharedCommand(String key, Object value) implements TraversalCommand {
        public SetSharedCommand {
            SpecParsers.requireNonBlankString(key, "SetSharedCommand.key");
        }
    }

    record MarkTerminalCommand(String reason) implements TraversalCommand {
    }

    record PruneSubtreeCommand(String reason) implements TraversalCommand {
    }

    record PruneFrontierCommand(
            boolean siblingsOnly,
            String nodeId,
            Integer minDepth,
            String reason
    ) implements TraversalCommand {
        public PruneFrontierCommand {
            if (nodeId != null) {
                SpecParsers.requireIdentifier(nodeId, "PruneFrontierCommand.nodeId");
            }
            if (minDepth != null && minDepth < 0) {
                throw new IllegalArgumentException("PruneFrontierCommand.minDepth must be >= 0, got: " + minDepth);
            }
            if (!siblingsOnly && nodeId == null && minDepth == null) {
                throw new IllegalArgumentException(
                        "PruneFrontierCommand requires at least one scope selector (siblingsOnly, nodeId, or minDepth)"
                );
            }
        }
    }

    record CompleteRunCommand(String reason) implements TraversalCommand {
    }

    record AbortRunCommand(String reason) implements TraversalCommand {
        public AbortRunCommand {
            SpecParsers.requireNonBlankString(reason, "AbortRunCommand.reason");
        }
    }
}
