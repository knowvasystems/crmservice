package com.kvs.crm.routing.service;

import java.util.UUID;

/** The outcome of one routing decision. owner is null when the lead went to the queue. */
public record RoutingResult(UUID owner, String reason) {

    public boolean isQueued() {
        return owner == null;
    }
}
