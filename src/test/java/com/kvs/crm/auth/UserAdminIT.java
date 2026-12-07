package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Adding users, temporary passwords, resets, deactivation and the audit trail (plan 12). Only users this test creates (emails
 * new-*) change, so the seeded accounts stay as they are for the other tests.
 */
@SpringBootTest
@ActiveProfiles("test")
class UserAdminIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_USER = new UserRef(RAVI, "REP");
    static final String CHOSEN = "another-password-2";

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    @BeforeEach
    void removeEarlierTestUsers() {
        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-%@acme.example.test' OR email LIKE 'new-%@other.example.test')";
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-%@acme.example.test' OR email LIKE 'new-%@other.example.test'");
        jdbc.update("DELETE FROM acmedata.branch WHERE code LIKE 'NEW-%'");
    }

    private static UserRef adminUser(JdbcTemplate jdbc) {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE role = 'ADMIN' AND tenant_id = ? "
                + "AND email NOT LIKE 'new-%@acme.example.test' ORDER BY created_at, id LIMIT 1", UUID.class, TENANT), "ADMIN");
    }

    private NewUser addUser(UserRef caller, String email, String role, List<UUID> branches) {
        return TenantContext.callAs(TENANT, () -> users.addUser(caller, "New User", email, null, role, 20, 5, "1.00", branches));
    }

    @org.junit.jupiter.api.Test
    void aManagerChangesARepsNameAndPhoneButNotAnAdmin() {
        NewUser rep = addUser(MANAGER_USER, "new-details-1@acme.example.test", "REP", null);
        TenantContext.runAs(TENANT, () -> users.updateDetails(MANAGER_USER, rep.userId(), "Renamed Rep", "+91 98700 00701"));

        assertThat(jdbc.queryForObject("SELECT name FROM common.users WHERE id = ?", String.class, rep.userId())).isEqualTo("Renamed Rep");
        assertThat(jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, rep.userId())).isEqualTo("+91 98700 00701");

        UserRef admin = adminUser(jdbc);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> users.updateDetails(MANAGER_USER, admin.id(), "Nope", null)))
                .isInstanceOf(ApiException.class);
    }

    private String resetAs(UserRef caller, UUID target) {
        return TenantContext.callAs(TENANT, () -> users.resetPassword(caller, target));
    }

    private void changeOwn(UserRef self, String current, String next) {
        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(self, current, next));
    }

    private int tokenVersion(UUID id) {
        return jdbc.queryForObject("SELECT token_version FROM common.users WHERE id = ?", Integer.class, id);
    }

    @Test
    void managerAddsARepWhoMustChangeTheTemporaryPassword() {
        NewUser added = addUser(MANAGER_USER, "new-rep1@acme.example.test", "REP", null);

        assertThat(added.temporaryPassword()).hasSize(12);
        var session = auth.login("new-rep1@acme.example.test", added.temporaryPassword());
        assertThat(session.user()).containsEntry("role", "REP").containsEntry("id", added.userId().toString())
                .containsEntry("mustChangePassword", true);
        assertThat(jdbc.queryForObject("SELECT max_active_leads FROM acmedata.rep_profile WHERE user_id = ?", Integer.class, added.userId()))
                .isEqualTo(20);
    }

    @Test
    void duplicateEmailIsRefused() {
        addUser(MANAGER_USER, "new-dup@acme.example.test", "REP", null);
        assertThatThrownBy(() -> addUser(MANAGER_USER, "NEW-DUP@acme.example.test", "REP", null))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("duplicate_user");
    }

    @Test
    void managersAddOnlyRepsAdminsAddAnyRoleAndRepsCannotAddAnyone() {
        assertThatThrownBy(() -> addUser(MANAGER_USER, "new-mgr-by-mgr@acme.example.test", "MANAGER", null))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("reps_only_for_managers");
        assertThatThrownBy(() -> addUser(REP_USER, "new-by-rep@acme.example.test", "REP", null))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
        assertThatThrownBy(() -> addUser(adminUser(jdbc), "new-boss@acme.example.test", "BOSS", null))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("role_invalid");

        NewUser manager = addUser(adminUser(jdbc), "new-mgr@acme.example.test", "MANAGER", null);
        assertThat(auth.login("new-mgr@acme.example.test", manager.temporaryPassword()).user()).containsEntry("role", "MANAGER");
    }

    @Test
    void theTemporaryPasswordIsChangedOnceAndEndsTheOldPassword() {
        NewUser added = addUser(MANAGER_USER, "new-self@acme.example.test", "REP", null);
        UserRef self = new UserRef(added.userId(), "REP");

        assertThatThrownBy(() -> changeOwn(self, "wrong-current", CHOSEN))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
        changeOwn(self, added.temporaryPassword(), CHOSEN);

        var session = auth.login("new-self@acme.example.test", CHOSEN);
        assertThat(session.user()).containsEntry("mustChangePassword", false);
        assertThatThrownBy(() -> auth.login("new-self@acme.example.test", added.temporaryPassword()))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
        assertThatThrownBy(() -> changeOwn(self, CHOSEN, CHOSEN))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("same_password");
    }

    @Test
    void aResetGivesANewTemporaryPasswordAndEndsSessions() {
        NewUser added = addUser(MANAGER_USER, "new-reset@acme.example.test", "REP", null);
        changeOwn(new UserRef(added.userId(), "REP"), added.temporaryPassword(), CHOSEN);
        int before = tokenVersion(added.userId());

        String temp = resetAs(MANAGER_USER, added.userId());

        assertThat(tokenVersion(added.userId())).isEqualTo(before + 1);
        assertThatThrownBy(() -> auth.login("new-reset@acme.example.test", CHOSEN))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
        assertThat(auth.login("new-reset@acme.example.test", temp).user()).containsEntry("mustChangePassword", true);
    }

    @Test
    void anExpiredTemporaryPasswordIsRefused() {
        NewUser added = addUser(MANAGER_USER, "new-expired@acme.example.test", "REP", null);
        jdbc.update("UPDATE common.users SET temp_password_expires_at = ? WHERE id = ?",
                Timestamp.from(clock.instant().minus(Duration.ofHours(1))), added.userId());

        assertThatThrownBy(() -> auth.login("new-expired@acme.example.test", added.temporaryPassword()))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("temporary_password_expired");
    }

    @Test
    void aDeactivatedUserCannotSignInUntilReactivated() {
        NewUser added = addUser(MANAGER_USER, "new-off@acme.example.test", "REP", null);
        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, added.userId(), false));

        assertThatThrownBy(() -> auth.login("new-off@acme.example.test", added.temporaryPassword()))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");

        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, added.userId(), true));
        assertThat(auth.login("new-off@acme.example.test", added.temporaryPassword()).user()).containsEntry("role", "REP");
    }

    @Test
    void managerCannotResetAnotherManagerAnAdminOrThemselves() {
        UUID otherManager = jdbc.queryForObject(
                "SELECT id FROM common.users WHERE role = 'MANAGER' AND tenant_id = ? AND id <> ? LIMIT 1", UUID.class, TENANT, MANAGER);
        UUID admin = adminUser(jdbc).id();

        assertThatThrownBy(() -> resetAs(MANAGER_USER, otherManager))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("reps_only");
        assertThatThrownBy(() -> resetAs(MANAGER_USER, admin))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("admin_account");
        assertThatThrownBy(() -> resetAs(MANAGER_USER, MANAGER))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("use_own_password");
    }

    @Test
    void managerCannotResetARepAtABranchTheyDoNotWorkAt() {
        UUID other = jdbc.queryForObject(
                "INSERT INTO acmedata.branch (tenant_id, code, name) VALUES (?, 'NEW-OTHER', 'Other branch') RETURNING id", UUID.class, TENANT);
        NewUser far = addUser(adminUser(jdbc), "new-far@acme.example.test", "REP", List.of(other));

        assertThatThrownBy(() -> resetAs(MANAGER_USER, far.userId()))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_your_rep");

        // An admin may reset that rep, wherever it works
        String temp = resetAs(adminUser(jdbc), far.userId());
        assertThat(auth.login("new-far@acme.example.test", temp).user()).containsEntry("mustChangePassword", true);
    }

    @Test
    void adminCannotResetAnotherAdminButCanResetAManager() {
        jdbc.update("INSERT INTO common.users (tenant_id, name, email, password_hash, role, active) VALUES (?, 'New Admin', "
                + "'new-admin@acme.example.test', ?, 'ADMIN', true)", TENANT, new BCryptPasswordEncoder().encode(CHOSEN));
        UUID otherAdmin = jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'new-admin@acme.example.test'", UUID.class);

        assertThatThrownBy(() -> resetAs(adminUser(jdbc), otherAdmin))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("admin_account");

        NewUser manager = addUser(adminUser(jdbc), "new-mgr2@acme.example.test", "MANAGER", null);
        String temp = resetAs(adminUser(jdbc), manager.userId());
        assertThat(auth.login("new-mgr2@acme.example.test", temp).user()).containsEntry("role", "MANAGER");
    }

    @Test
    void userOfAnotherTenantIsNotFound() {
        jdbc.update("INSERT INTO common.users (tenant_id, name, email, password_hash, role, active) VALUES ('othertenant', 'Other', "
                + "'new-other@other.example.test', ?, 'REP', true)", new BCryptPasswordEncoder().encode(CHOSEN));
        UUID outsider = jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'new-other@other.example.test'", UUID.class);

        assertThatThrownBy(() -> resetAs(MANAGER_USER, outsider)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> resetAs(adminUser(jdbc), outsider)).isInstanceOf(ApiException.class);
    }

    @Test
    void changesToAUserAreAudited() {
        NewUser added = addUser(MANAGER_USER, "new-audit@acme.example.test", "REP", null);
        resetAs(MANAGER_USER, added.userId());
        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, added.userId(), false));

        List<String> actions = jdbc.queryForList(
                "SELECT action FROM acmedata.user_audit WHERE target_id = ? ORDER BY created_at, action", String.class, added.userId());
        assertThat(actions).containsExactlyInAnyOrder("CREATED", "RESET", "DEACTIVATED");
    }
}
