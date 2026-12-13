package io.webvisitor.controlplane.strategy.adapter.persistence;

import io.webvisitor.contracts.enums.StrategyStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface StrategyRepository extends JpaRepository<StrategyEntity, UUID> {

    Optional<StrategyEntity> findByTargetIdAndNodeIdAndStatus(String targetId, String nodeId, StrategyStatus status);

    Optional<StrategyEntity> findByTargetIdAndNodeIdAndVersion(String targetId, String nodeId, int version);

    @Query("SELECT COALESCE(MAX(s.version), 0) FROM StrategyEntity s WHERE s.targetId = :targetId AND s.nodeId = :nodeId")
    int findMaxVersion(@Param("targetId") String targetId, @Param("nodeId") String nodeId);
}
