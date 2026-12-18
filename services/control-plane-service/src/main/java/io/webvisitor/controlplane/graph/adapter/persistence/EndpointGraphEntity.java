package io.webvisitor.controlplane.graph.adapter.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "endpoint_graphs")
public class EndpointGraphEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Transient
    private boolean isNew = true;

    @Column(name = "target_id", nullable = false, length = 128)
    private String targetId;

    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "is_active", nullable = false)
    private boolean active;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "graph_definition", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> graphDefinition;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected EndpointGraphEntity() {
    }

    public EndpointGraphEntity(
            UUID id,
            String targetId,
            int version,
            boolean active,
            Map<String, Object> graphDefinition,
            Instant createdAt
    ) {
        this.id = id;
        this.targetId = targetId;
        this.version = version;
        this.active = active;
        this.graphDefinition = graphDefinition;
        this.createdAt = createdAt;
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

    public int getVersion() {
        return version;
    }

    public boolean isActive() {
        return active;
    }

    public void deactivate() {
        this.active = false;
    }

    public Map<String, Object> getGraphDefinition() {
        return graphDefinition;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
