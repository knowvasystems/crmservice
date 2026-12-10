package com.kvs.crm.sales;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.sales.service.LeadTypeSettings;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Buy switch (docs/plans/22-buy-switch.md): on with no row, admins only, and with it off the order is refused */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class LeadTypeSettingsIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired LeadTypeSettings settings;
    @Autowired LeadStageService stages;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
        clearSetting();
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
    }

    @AfterEach
    void clearSetting() {
        jdbc.update("DELETE FROM " + SCHEMA + ".tenant_setting WHERE name = 'lead_buy_enabled'");
        jdbc.update("DELETE FROM " + SCHEMA + ".settings_audit WHERE area = 'sales.lead_types'");
    }

    private boolean buyEnabled() {
        return TenantContext.callAs(TENANT, settings::buyEnabled);
    }

    @Test
    void buyIsOnUntilAnAdminTurnsItOff() {
        assertThat(buyEnabled()).isTrue();

        assertThat(TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(admin, false))).isFalse();
        assertThat(buyEnabled()).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".settings_audit WHERE area = 'sales.lead_types'", Integer.class))
                .isEqualTo(1);

        assertThat(TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(admin, true))).isTrue();
        assertThat(buyEnabled()).isTrue();
    }

    @Test
    void onlyAnAdminChangesIt() {
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(MANAGER_USER, false)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(REP_RAVI, false)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(admin, null)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("buy_enabled_required");
        assertThat(buyEnabled()).isTrue();
    }

    @Test
    void withBuyOffTheOrderAndTheAddressCopyAreRefused() {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, RAVI);
        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 2, "M", "7 Park Street, Pune", NOW));

        TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(admin, false));
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 3, null, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("buy_off");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.saveAddressToContact(REP_RAVI, lead, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("buy_off");
        // The saved order stays, so turning Buy back on shows it again
        assertThat(jdbc.queryForObject("SELECT quantity FROM " + SCHEMA + ".deals WHERE id = ?", Integer.class, lead)).isEqualTo(2);

        TenantContext.callAs(TENANT, () -> settings.setBuyEnabled(admin, true));
        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 3, null, null, NOW));
        assertThat(jdbc.queryForObject("SELECT quantity FROM " + SCHEMA + ".deals WHERE id = ?", Integer.class, lead)).isEqualTo(3);
    }
}
