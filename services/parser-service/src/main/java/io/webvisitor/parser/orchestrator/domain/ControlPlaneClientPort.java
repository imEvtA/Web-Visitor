package io.webvisitor.parser.orchestrator.domain;

import io.webvisitor.parser.validator.domain.TargetPolicyConfig;

import java.util.Optional;

public interface ControlPlaneClientPort {

    Optional<String> fetchScriptBody(String scriptUri);

    Optional<TargetPolicyConfig> fetchTargetConfig(String targetId);
}
