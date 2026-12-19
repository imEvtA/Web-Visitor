package io.webvisitor.fetcher;

import io.webvisitor.fetcher.traversal.adapter.ValkeyFsmStateAdapter;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePortContractTest;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.concurrent.atomic.AtomicInteger;

@Tag("integration")
@SpringBootTest(properties = {
        "fetcher.scheduling.enabled=false",
        "spring.kafka.listener.auto-startup=false"
})
@Testcontainers
class ValkeyFsmStateContractIntegrationTest extends FsmStatePortContractTest {

    @Container
    static final GenericContainer<?> VALKEY = new GenericContainer<>("valkey/valkey:8-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("valkey.cache.host", VALKEY::getHost);
        registry.add("valkey.cache.port", () -> VALKEY.getMappedPort(6379));
        registry.add("valkey.state.host", VALKEY::getHost);
        registry.add("valkey.state.port", () -> VALKEY.getMappedPort(6379));
    }

    @Autowired
    private ValkeyFsmStateAdapter fsmStateAdapter;

    private final AtomicInteger counter = new AtomicInteger();

    @Override
    protected FsmStatePort fsm() {
        return fsmStateAdapter;
    }

    @Override
    protected String uniqueTarget(String suffix) {
        return "vk-" + suffix + "-" + counter.incrementAndGet();
    }
}
