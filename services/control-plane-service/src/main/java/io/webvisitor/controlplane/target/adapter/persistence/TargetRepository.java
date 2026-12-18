package io.webvisitor.controlplane.target.adapter.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface TargetRepository extends JpaRepository<TargetEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM TargetEntity t WHERE t.id = :id")
    Optional<TargetEntity> findByIdForUpdate(@Param("id") String id);
}
