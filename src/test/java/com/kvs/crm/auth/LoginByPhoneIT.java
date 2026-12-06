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
import org.springframework.test.context.ActiveProfiles;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Signing in with an email or a phone number (the sign-in name) */
@SpringBootTest
@ActiveProfiles("test")
class LoginByPhoneIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final String EMAIL = "new-phone-1@acme.example.test";
    static final String PHONE = "+91 98700 00501";

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void addOneRepWithAPhone() {
        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-phone-%@acme.example.test')";
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-phone-%@acme.example.test'");
    }

    private String temporaryPassword() {
        NewUser added = TenantContext.callAs(TENANT,
                () -> users.addUser(MANAGER_USER, "Phone Rep", EMAIL, PHONE, "REP", 20, 5, "1.00", null));
        return added.temporaryPassword();
    }

    @Test
    void theEmailStillSignsIn() {
        String temp = temporaryPassword();
        assertThat(auth.login(EMAIL, temp).user()).containsEntry("email", EMAIL);
    }

    @Test
    void thePhoneSignsInInAnyForm() {
        String temp = temporaryPassword();
        assertThat(auth.login(PHONE, temp).user()).containsEntry("email", EMAIL);
        assertThat(auth.login("9870000501", temp).user()).containsEntry("email", EMAIL);
        assertThat(auth.login("+919870000501", temp).user()).containsEntry("email", EMAIL);
        assertThat(auth.login("919870000501", temp).user()).containsEntry("email", EMAIL);
    }

    @Test
    void aWrongPhoneOrPasswordIsRefusedTheSameWay() {
        String temp = temporaryPassword();
        assertThatThrownBy(() -> auth.login("9870000502", temp))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
        assertThatThrownBy(() -> auth.login(PHONE, "not-the-password"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
    }

    @Test
    void aShortNumberIsNotAPhone() {
        temporaryPassword();
        assertThatThrownBy(() -> auth.login("00501", "anything"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("invalid_credentials");
    }
}
