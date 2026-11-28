package com.kvs.crm.channel.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Which tenant a WhatsApp phone_number_id or an ExoPhone belongs to. Lives in the shared common schema. */
@Entity
@Table(name = "channel_number", schema = "common")
@IdClass(ChannelNumberId.class)
@Getter
@Setter
@NoArgsConstructor
public class ChannelNumber {

    @Id
    @Column(nullable = false)
    private String provider;

    @Id
    @Column(name = "external_id", nullable = false)
    private String externalId;

    @Column(name = "tenant_id", nullable = false)
    private String tenantId;

    private String label;
}
