package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Creating reps, passwords and resets. Only users this test creates (emails new-*) get a password changed, so the seeded
 * accounts and their dev password stay as they are for the other tests.
 */
@SpringBootTest
@ActiveProfiles("test")
class UserAdminIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_USER = new UserRef(RAVI, "REP");
    static final String NEW_PASSWORD = "a-new-password-1";

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void removeEarlierTestUsers() {
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN (SELECT id FROM common.users WHERE email LIKE 'new-%@acme.example.test')");
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN (SELECT id FROM common.users WHERE email LIKE 'new-%@acme.example.test')");
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-%@acme.example.test'");
    }

    private UUID createRep(String email, String password) {
        return TenantContext.callAs(TENANT, () -> users.createRep(MANAGER_USER, "New Rep", email, null, password, 20, 5, "1.00"));
    }

    @Test
    void managerCreatesARepWhoCanSignIn() {
        UUID id = createRep("new-rep1@acme.example.test", NEW_PASSWORD);

        var session = auth.login("new-rep1@acme.example.test", NEW_PASSWORD);
        assertThat(session.user()).containsEntry("role", "REP").containsEntry("id", id.toString());
        assertThat(jdbc.queryForObject("SELECT max_active_leads FROM acmedata.rep_profile WHERE user_id = ?", Integer.class, id))
                .isEqualTo(20);
    }

    @Test
    void duplicateEmailIsRefused() {
        createRep("new-dup@acme.example.test", NEW_PASSWORD);
        assertThatThrownBy(() -> createRep("NEW-DUP@acme.example.test", NEW_PASSWORD))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("duplicate_user");
    }

    @Test
    void shortPasswordIsRefusedAndRepsCannotCreateReps() {
        assertThatThrownBy(() -> createRep("new-short@acme.example.test", "short"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("weak_password");
        assertThatThrownBy(() -> TenantContext.callAs(TENANT,
                () -> users.createRep(REP_USER, "X", "new-x@acme.example.test", null, NEW_PASSWORD, 1, 1, "1.00")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
    }

    @Test
    void repChangesOwnPasswordWithTheCurrentOne() {
        UUID id = createRep("new-self@acme.example.test", NEW_PASSWORD);
        UserRef self = new UserRef(id, "REP");

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            users.changeOwnPassword(self, "wrong-current", "another-password-2");
            return null;
        })).isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");

        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(self, NEW_PASSWORD, "another-password-2"));
        auth.login("new-self@acme.example.test", "another-password-2");
        assertThatThrownBy(() -> auth.login("new-self@acme.example.test", NEW_PASSWORD))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
    }

    @Test
    void managerResetsARepsPassword() {
        UUID id = createRep("new-reset@acme.example.test", NEW_PASSWORD);

        TenantContext.runAs(TENANT, () -> users.resetPassword(MANAGER_USER, id, "reset-password-3"));
        auth.login("new-reset@acme.example.test", "reset-password-3");
    }
}
