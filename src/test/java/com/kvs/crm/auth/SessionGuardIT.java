package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * SessionGuard over real HTTP (plan 12, Phase 2): a session ends when its password is reset or its user deactivated, and
 * a user with a temporary password can reach only the calls that let them choose their own.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SessionGuardIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final String CHOSEN = "another-password-2";
    /** An admin-only call, so a rep gets 403 for the role and the guard's answer shows first when it applies */
    static final String ADMIN_ONLY = "/api/v1/channel/settings/whatsapp/app";

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;

    @BeforeEach
    void removeEarlierTestUsers() {
        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-guard-%@acme.example.test')";
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-guard-%@acme.example.test'");
    }

    private NewUser addRep(String email) {
        return TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Guard Rep", email, null, "REP", 20, 5, "1.00", null));
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    @Test
    void aSessionEndsWhenThePasswordIsReset() {
        NewUser added = addRep("new-guard-1@acme.example.test");
        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(new UserRef(added.userId(), "REP"), added.temporaryPassword(), CHOSEN));
        String token = auth.login("new-guard-1@acme.example.test", CHOSEN).accessToken();
        assertThat(get("/api/v1/auth/me", token).getStatusCode()).isEqualTo(HttpStatus.OK);

        TenantContext.runAs(TENANT, () -> users.resetPassword(MANAGER_USER, added.userId()));

        ResponseEntity<String> after = get("/api/v1/auth/me", token);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(after.getBody()).contains("token_revoked");
    }

    @Test
    void aUserWithATemporaryPasswordCanOnlyChooseANewOne() {
        NewUser added = addRep("new-guard-2@acme.example.test");
        String temp = auth.login("new-guard-2@acme.example.test", added.temporaryPassword()).accessToken();

        ResponseEntity<String> blocked = get(ADMIN_ONLY, temp);
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(blocked.getBody()).contains("password_change_required");
        assertThat(get("/api/v1/auth/me", temp).getStatusCode()).isEqualTo(HttpStatus.OK);

        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(new UserRef(added.userId(), "REP"), added.temporaryPassword(), CHOSEN));
        String fresh = auth.login("new-guard-2@acme.example.test", CHOSEN).accessToken();
        ResponseEntity<String> allowed = get(ADMIN_ONLY, fresh);
        assertThat(allowed.getBody()).doesNotContain("password_change_required");

        // The old temporary token is refused now that the password has changed
        assertThat(get(ADMIN_ONLY, temp).getBody()).contains("token_revoked");
    }

    @Test
    void aDeactivatedUsersSessionEnds() {
        NewUser added = addRep("new-guard-3@acme.example.test");
        String token = auth.login("new-guard-3@acme.example.test", added.temporaryPassword()).accessToken();

        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, added.userId(), false));

        ResponseEntity<String> after = get("/api/v1/auth/me", token);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(after.getBody()).contains("token_revoked");
    }
}
