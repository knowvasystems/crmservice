package com.kvs.crm.config;

import com.kvs.core.tenancy.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PrePersist;

/**
 * Base for entities in a tenant schema. Fills {@code tenant_id} from the tenant the request or job runs for, and refuses to
 * save without one: a row with no tenant would be invisible to the tenant's own queries and could leak to another tenant's.
 */
@MappedSuperclass
public abstract class TenantOwnedEntity {

    @Column(name = "tenant_id", nullable = false, updatable = false, length = 100)
    private String tenantId;

    public String getTenantId() {
        return tenantId;
    }

    @PrePersist
    void stampTenant() {
        String current = TenantContext.currentOrNull();
        if (current == null || current.isBlank()) {
            throw new IllegalStateException("No tenant is set for this write; refusing to save " + getClass().getSimpleName());
        }
        if (tenantId == null) {
            tenantId = current;
        } else if (!tenantId.equals(current)) {
            throw new IllegalStateException("Entity belongs to another tenant than the one it is saved for");
        }
    }
}
