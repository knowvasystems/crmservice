package com.kvs.crm.exotel;

import com.kvs.crm.channel.service.ChannelSettings;
import org.springframework.stereotype.Component;

/**
 * Checks the shared secret that Exotel sends back in the ?k= parameter of each URL. The secret is saved in Settings, and
 * the one from before the last rotation is accepted for 24 hours. Constant-time compare. Blank refuses everything.
 */
@Component
public class ExotelGuard {

    private final ChannelSettings settings;

    public ExotelGuard(ChannelSettings settings) {
        this.settings = settings;
    }

    public boolean allowed(String presented) {
        return settings.acceptsExotelSecret(presented);
    }
}
