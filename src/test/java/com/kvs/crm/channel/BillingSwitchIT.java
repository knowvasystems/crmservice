package com.kvs.crm.channel;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.BillingSwitchService;
import com.kvs.crm.channel.service.BillingSwitchService.SwitchRequest;
import com.kvs.crm.channel.service.BillingSwitchService.Switches;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.core.tenancy.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Billing tab's two switches: off by default, saved one at a time, admins only. Runs against wacrm_test. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BillingSwitchIT {

    static final String TENANT = RoutingFixtures.TENANT;

    @Autowired BillingSwitchService billing;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;
    UserRef manager;

    @BeforeEach
    void startClean() {
        jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name IN ('billing_template_outside_window', 'billing_spend_alert')");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'channel.billing'");
        admin = userRef("admin@test", "ADMIN");
        manager = userRef("manager@test", "MANAGER");
    }

    private UserRef userRef(String email, String role) {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email), role);
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    @Test
    void bothSwitchesAreOffUntilAdminTurnsThemOn() {
        Switches now = inTenant(() -> billing.view(admin));
        assertThat(now).isEqualTo(new Switches(false, false));
    }

    @Test
    void eachSwitchSavesOnItsOwnAndLeavesTheOtherAlone() {
        inTenant(() -> billing.save(admin, new SwitchRequest(true, null)));
        Switches afterFirst = inTenant(() -> billing.view(admin));
        assertThat(afterFirst).isEqualTo(new Switches(true, false));

        inTenant(() -> billing.save(admin, new SwitchRequest(null, true)));
        Switches afterSecond = inTenant(() -> billing.view(admin));
        assertThat(afterSecond).isEqualTo(new Switches(true, true));

        inTenant(() -> billing.save(admin, new SwitchRequest(false, null)));
        assertThat(inTenant(() -> billing.view(admin))).isEqualTo(new Switches(false, true));
    }

    @Test
    void aManagerCannotReadOrChangeThem() {
        assertThatThrownBy(() -> inTenant(() -> billing.view(manager))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> inTenant(() -> billing.save(manager, new SwitchRequest(true, true)))).isInstanceOf(RuntimeException.class);
        assertThat(inTenant(() -> billing.view(admin))).isEqualTo(new Switches(false, false));
    }
}
