package io.webvisitor.parser.vm.domain;

public interface ScriptRunnerPort {

    ScriptExecutionResult execute(ScriptExecutionRequest request);
}
