package io.webvisitor.controlplane.target.adapter.persistence;

import io.webvisitor.contracts.enums.TargetStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;

@Entity
@Table(name = "targets")
public class TargetEntity {

    @Id
    @Column(name = "id", nullable = false, length = 128)
    private String id;

    @Column(name = "name", nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private TargetStatus status;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "policy", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> policy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "output_schema", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> outputSchema;

    /**
     * Boxed {@link Integer} so Spring Data JPA recognizes unsaved assigned-ID entities as new
     * ({@code lockVersion == null -> em.persist()}) instead of silently merging/overwriting on concurrent creates.
     */
    @Version
    @Column(name = "lock_version", nullable = false)
    private Integer lockVersion;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected TargetEntity() {
    }

    public TargetEntity(
            String id,
            String name,
            TargetStatus status,
            Map<String, Object> policy,
            Map<String, Object> outputSchema,
            Instant now
    ) {
        this.id = id;
        this.name = name;
        this.status = status;
        this.policy = policy;
        this.outputSchema = outputSchema;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public TargetStatus getStatus() {
        return status;
    }

    public void setStatus(TargetStatus status, Instant updatedAt) {
        this.status = status;
        this.updatedAt = updatedAt;
    }

    public Map<String, Object> getPolicy() {
        return policy;
    }

    public Map<String, Object> getOutputSchema() {
        return outputSchema;
    }

    public int getLockVersion() {
        return lockVersion != null ? lockVersion : 0;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
