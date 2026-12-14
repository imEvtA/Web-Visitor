package io.webvisitor.parser.vm.domain;

public record ScriptExecutionRequest(
        String targetId,
        String nodeId,
        int strategyVersion,
        String scriptBody,
        String rawContent,
        String contentType,
        String url,
        int httpStatus
) {
}
