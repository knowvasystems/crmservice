package com.kvs.crm.web;

import com.kvs.crm.auth.service.UserDirectory;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.springframework.stereotype.Component;

import java.security.Principal;

/** The signed-in user for a request. A request with no matching active user is refused. */
@Component
public class CurrentUser {

    private final UserDirectory users;

    public CurrentUser(UserDirectory users) {
        this.users = users;
    }

    public UserRef require(Principal principal) {
        return users.byEmail(principal == null ? null : principal.getName())
                .orElseThrow(() -> ApiException.forbidden("unknown_user", "No active user matches this sign-in"));
    }
}
