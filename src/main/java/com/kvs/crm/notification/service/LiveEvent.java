package com.kvs.crm.notification.service;

import java.util.Map;
import java.util.UUID;

/**
 * One live update. It goes to the rep userId (when set) and, when managers is true, to every manager in the tenant.
 * Types: lead.assigned, lead.reassigned, lead.message, lead.sla_warning, alert.created.
 */
public record LiveEvent(String tenant, UUID userId, boolean managers, String type, Map<String, Object> data) {

    public static LiveEvent toRep(String tenant, UUID userId, String type, Map<String, Object> data) {
        return new LiveEvent(tenant, userId, false, type, data);
    }

    /** To the rep who owns the lead (may be null for an unowned lead), and to the managers */
    public static LiveEvent toOwnerAndManagers(String tenant, UUID owner, String type, Map<String, Object> data) {
        return new LiveEvent(tenant, owner, true, type, data);
    }

    public static LiveEvent toManagers(String tenant, String type, Map<String, Object> data) {
        return new LiveEvent(tenant, null, true, type, data);
    }
}
