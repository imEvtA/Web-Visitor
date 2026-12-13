package io.webvisitor.fetcher.classifier.domain;

import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;

public interface EventPublisherPort {

    void publishNewPage(String key, NewPageEvent event);

    void publishDlq(String key, DlqEvent event);
}
