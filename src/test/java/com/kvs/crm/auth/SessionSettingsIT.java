package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.SessionSettingsService;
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
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The idle sign-out time (Settings > Session): the default, an admin's change, and what is refused (plan 12/13 follow-on). */
@SpringBootTest
@ActiveProfiles("test")
class SessionSettingsIT {

    @Autowired SessionSettingsService sessions;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void startFromTheDefault() {
        TenantContext.runAs(TENANT, () -> jdbc.update("DELETE FROM session_settings"));
    }

    private UserRef adminUser() {
        UUID id = jdbc.queryForObject("SELECT id FROM common.users WHERE role = 'ADMIN' AND tenant_id = ? "
                + "AND email NOT LIKE 'new-%@acme.example.test' ORDER BY created_at, id LIMIT 1", UUID.class, TENANT);
        return new UserRef(id, "ADMIN");
    }

    @Test
    void theDefaultIsThirtyMinutesUntilAnAdminChangesIt() {
        assertThat(TenantContext.callAs(TENANT, () -> sessions.idleMinutes())).isEqualTo(SessionSettingsService.DEFAULT_IDLE_MINUTES);

        TenantContext.runAs(TENANT, () -> sessions.save(adminUser(), 120));

        assertThat(TenantContext.callAs(TENANT, () -> sessions.idleMinutes())).isEqualTo(120);
    }

    @Test
    void aManagerCannotChangeIt() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> sessions.save(MANAGER_USER, 60)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("admins_only");
        assertThat(TenantContext.callAs(TENANT, () -> sessions.idleMinutes())).isEqualTo(SessionSettingsService.DEFAULT_IDLE_MINUTES);
    }

    @Test
    void valuesOutsideTheRangeAreRefused() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> sessions.save(adminUser(), 4)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("idle_minutes_out_of_range");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> sessions.save(adminUser(), 481)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("idle_minutes_out_of_range");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> sessions.save(adminUser(), null)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("idle_minutes_out_of_range");
    }

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
}
