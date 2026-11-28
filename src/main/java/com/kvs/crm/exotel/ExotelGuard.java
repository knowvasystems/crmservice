package com.kvs.crm.exotel;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Checks the shared secret that Exotel sends back in the ?k= parameter of each URL. Constant-time compare. */
@Component
public class ExotelGuard {

    private final byte[] secret;

    public ExotelGuard(ExotelProperties props) {
        this.secret = props.urlSecret().getBytes(StandardCharsets.UTF_8);
    }

    public boolean allowed(String presented) {
        if (secret.length == 0 || presented == null) {
            return false;
        }
        return MessageDigest.isEqual(secret, presented.getBytes(StandardCharsets.UTF_8));
    }
}
