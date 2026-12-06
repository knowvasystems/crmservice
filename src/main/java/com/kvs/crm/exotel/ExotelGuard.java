package com.kvs.crm.exotel;

import com.kvs.core.tenancy.TenantSchemaResolver;
import com.kvs.crm.channel.service.ChannelSettings;
import org.springframework.stereotype.Component;

/**
 * Checks the secret that Exotel sends back in the ?k= parameter of each URL. Each tenant has its own secret, saved in its
 * Settings, and the one from before the last rotation is accepted for 24 hours. The tenant is found from the ExoPhone first,
 * then that tenant's secret is checked. Constant-time compare. Blank refuses everything.
 *
 * <p>A paused tenant (common.tenants.status = SUSPENDED) and a tenant the router does not know yet are refused too, with the
 * same answer as a wrong secret: the WhatsApp webhook already ignores a paused tenant's app secret, and a call must not ring
 * the reps of a tenant that has been paused (docs/plans/18-second-tenant.md, S3).</p>
 */
@Component
public class ExotelGuard {

    private final ChannelSettings settings;
    private final TenantSchemaResolver tenants;

    public ExotelGuard(ChannelSettings settings, TenantSchemaResolver tenants) {
        this.settings = settings;
        this.tenants = tenants;
    }

    public boolean allowed(String tenantId, String presented) {
        if (!tenants.knows(tenantId) || tenants.isSuspended(tenantId)) {
            return false;
        }
        return settings.acceptsExotelSecret(tenantId, presented);
    }
}
