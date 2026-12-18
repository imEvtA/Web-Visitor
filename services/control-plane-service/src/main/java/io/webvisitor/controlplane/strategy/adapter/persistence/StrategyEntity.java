package io.webvisitor.controlplane.strategy.adapter.persistence;

import io.webvisitor.contracts.enums.StrategyStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "strategies")
public class StrategyEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Transient
    private boolean isNew = true;

    @Column(name = "target_id", nullable = false, length = 128)
    private String targetId;

    @Column(name = "node_id", nullable = false, length = 128)
    private String nodeId;

    @Column(name = "version", nullable = false)
    private int version;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private StrategyStatus status;

    @Column(name = "language", nullable = false, length = 16)
    private String language;

    @Column(name = "script_body", nullable = false, columnDefinition = "text")
    private String scriptBody;

    @Column(name = "created_by", nullable = false, length = 32)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected StrategyEntity() {
    }

    public StrategyEntity(
            UUID id,
            String targetId,
            String nodeId,
            int version,
            StrategyStatus status,
            String language,
            String scriptBody,
            String createdBy,
            Instant now
    ) {
        this.id = id;
        this.targetId = targetId;
        this.nodeId = nodeId;
        this.version = version;
        this.status = status;
        this.language = language;
        this.scriptBody = scriptBody;
        this.createdBy = createdBy;
        this.createdAt = now;
        this.updatedAt = now;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    public String getTargetId() {
        return targetId;
    }

    public String getNodeId() {
        return nodeId;
    }

    public int getVersion() {
        return version;
    }

    public StrategyStatus getStatus() {
        return status;
    }

    public void archive(Instant updatedAt) {
        this.status = StrategyStatus.ARCHIVED;
        this.updatedAt = updatedAt;
    }

    public String getLanguage() {
        return language;
    }

    public String getScriptBody() {
        return scriptBody;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
