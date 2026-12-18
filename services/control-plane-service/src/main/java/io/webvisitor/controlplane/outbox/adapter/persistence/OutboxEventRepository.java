package io.webvisitor.controlplane.outbox.adapter.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {

    @Query(value = "SELECT pg_try_advisory_xact_lock(:lockKey)", nativeQuery = true)
    boolean tryAcquirePublisherLock(@Param("lockKey") long lockKey);

    @Query(
            value = "SELECT * FROM outbox_events WHERE status = 'PENDING' ORDER BY seq ASC LIMIT :limit FOR UPDATE",
            nativeQuery = true
    )
    List<OutboxEventEntity> findPendingBatchForUpdate(@Param("limit") int limit);

    long countByStatus(String status);
}
