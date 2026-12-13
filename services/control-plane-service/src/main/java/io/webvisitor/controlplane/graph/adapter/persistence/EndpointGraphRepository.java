package io.webvisitor.controlplane.graph.adapter.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface EndpointGraphRepository extends JpaRepository<EndpointGraphEntity, UUID> {

    Optional<EndpointGraphEntity> findByTargetIdAndActiveTrue(String targetId);

    @Query("SELECT COALESCE(MAX(g.version), 0) FROM EndpointGraphEntity g WHERE g.targetId = :targetId")
    int findMaxVersionByTargetId(@Param("targetId") String targetId);
}
