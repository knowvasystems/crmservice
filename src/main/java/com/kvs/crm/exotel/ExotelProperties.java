package com.kvs.crm.exotel;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Exotel settings. A blank URL secret refuses every Exotel request, so nothing is open by default. */
@ConfigurationProperties(prefix = "crm.exotel")
public record ExotelProperties(String urlSecret) {

    public ExotelProperties {
        urlSecret = urlSecret == null ? "" : urlSecret;
    }
}
