package io.webvisitor.parser.validator.domain;

import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;

public interface OutputValidatorPort {

    void validateAndEmit(
            NewPageEvent pageEvent,
            int strategyVersion,
            ScriptExecutionResult vmResult,
            TargetPolicyConfig policyConfig
    );
}
