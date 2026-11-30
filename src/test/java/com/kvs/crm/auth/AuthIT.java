package com.kvs.crm.auth;

import com.kvs.core.service.JwtTokenService;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sign-in against the seeded users (dev password from database/master/04) */
@SpringBootTest
@ActiveProfiles("test")
class AuthIT {

    static final String DEV_PASSWORD = "dev-only-password";

    @Autowired AuthService auth;
    @Autowired JwtTokenService tokens;

    @Test
    void validLoginReturnsATokenThatCarriesTheTenantAndUser() {
        var session = auth.login("manager@acme.example.test", DEV_PASSWORD);

        assertThat(tokens.claimText(session.accessToken(), "tenantId")).isEqualTo(TENANT);
        assertThat(tokens.claimText(session.accessToken(), "userId")).isEqualTo(MANAGER.toString());
        assertThat(tokens.extractUsername(session.accessToken())).isEqualTo("manager@acme.example.test");
        assertThat(session.user()).containsEntry("role", "MANAGER");
    }

    @Test
    void theSessionCarriesTheTenantsDisplayName() {
        var session = auth.login("manager@acme.example.test", DEV_PASSWORD);

        assertThat(session.user()).containsEntry("tenantName", "Raghavan Naturopathy");
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSameAnswer() {
        assertThatThrownBy(() -> auth.login("manager@acme.example.test", "wrong"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
        assertThatThrownBy(() -> auth.login("nobody@acme.example.test", "wrong"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
    }

    @Test
    void refreshGivesANewTokenForAnActiveUser() {
        var session = auth.refresh(new UserRef(MANAGER, "MANAGER"));
        assertThat(tokens.claimText(session.accessToken(), "tenantId")).isEqualTo(TENANT);
        assertThat(auth.me(new UserRef(MANAGER, "MANAGER"))).containsEntry("email", "manager@acme.example.test");
    }
}
