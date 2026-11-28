package com.kvs.crm.channel.entity;

import java.io.Serializable;
import java.util.Objects;

/** Composite key of common.channel_number */
public class ChannelNumberId implements Serializable {

    private String provider;
    private String externalId;

    public ChannelNumberId() {
    }

    public ChannelNumberId(String provider, String externalId) {
        this.provider = provider;
        this.externalId = externalId;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ChannelNumberId other)) return false;
        return Objects.equals(provider, other.provider) && Objects.equals(externalId, other.externalId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(provider, externalId);
    }
}
