package io.webvisitor.parser.validator.domain;

import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.ExecEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;

public interface ParserEventPublisherPort {

    void publishParsedData(String key, ParsedDataEvent event);

    void publishExec(String key, ExecEvent event);

    void publishDlq(String key, DlqEvent event);
}
