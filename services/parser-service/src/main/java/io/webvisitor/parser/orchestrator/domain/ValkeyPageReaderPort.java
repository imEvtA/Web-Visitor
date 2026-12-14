package io.webvisitor.parser.orchestrator.domain;

import java.util.Optional;

/**
 * Strictly Read-Only access to {@code cacheValkey} page payloads. Never writes or deletes keys.
 */
public interface ValkeyPageReaderPort {

    Optional<byte[]> readPage(String valkeyKey);
}
