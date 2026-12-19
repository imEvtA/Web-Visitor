package io.webvisitor.fetcher.traversal.support;

import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePortContractTest;

import java.util.concurrent.atomic.AtomicInteger;

class InMemoryFsmStateContractTest extends FsmStatePortContractTest {

    private final InMemoryFsmState fsm = new InMemoryFsmState();
    private final AtomicInteger counter = new AtomicInteger();

    @Override
    protected FsmStatePort fsm() {
        return fsm;
    }

    @Override
    protected String uniqueTarget(String suffix) {
        return "mem-" + suffix + "-" + counter.incrementAndGet();
    }
}
