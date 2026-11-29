package com.kvs.crm.sales.service;

import java.util.UUID;

/** A lead was marked Lost. Published inside the change; listeners run after it commits. */
public record LeadLost(UUID dealId) {
}
