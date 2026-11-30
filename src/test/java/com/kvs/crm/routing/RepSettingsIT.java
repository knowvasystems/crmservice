package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.RepSettingsService;
import com.kvs.crm.routing.service.RepSettingsService.Shift;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A manager sets a rep's shifts and skills. Uses its own rep and skill, removed after each test. */
@SpringBootTest
@ActiveProfiles("test")
class RepSettingsIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_USER = new UserRef(RAVI, "REP");
    static final String EMAIL = "new-settings@acme.example.test";
    static final String SKILL_CODE = "new-settings-lang";

    @Autowired UserAdminService users;
    @Autowired RepSettingsService settings;
    @Autowired JdbcTemplate jdbc;

    private UUID rep;

    @BeforeEach
    @AfterEach
    void removeTestData() {
        jdbc.update("DELETE FROM acmedata.rep_shift WHERE user_id IN (SELECT id FROM common.users WHERE email = ?)", EMAIL);
        jdbc.update("DELETE FROM acmedata.rep_skill WHERE user_id IN (SELECT id FROM common.users WHERE email = ?)", EMAIL);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN (SELECT id FROM common.users WHERE email = ?)", EMAIL);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN (SELECT id FROM common.users WHERE email = ?)", EMAIL);
        jdbc.update("DELETE FROM common.users WHERE email = ?", EMAIL);
        jdbc.update("DELETE FROM acmedata.skill WHERE code = ?", SKILL_CODE);
    }

    private UUID newRep() {
        return TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Settings Rep", EMAIL, null, "REP", 20, 5, "1.00", null).userId());
    }

    private UUID newSkill() {
        jdbc.update("INSERT INTO acmedata.skill (tenant_id, type, code, label) VALUES (?, 'LANGUAGE', ?, 'Test')", TENANT, SKILL_CODE);
        return jdbc.queryForObject("SELECT id FROM acmedata.skill WHERE code = ?", UUID.class, SKILL_CODE);
    }

    @Test
    void managerSavesShiftsAndSkillsAndSeesThemBack() {
        rep = newRep();
        UUID skill = newSkill();

        TenantContext.runAs(TENANT, () -> settings.replaceShifts(MANAGER_USER, rep,
                List.of(new Shift(1, "10:00", "14:00"), new Shift(1, "14:00", "19:00"), new Shift(6, "10:00", "15:00"))));
        TenantContext.runAs(TENANT, () -> settings.replaceSkills(MANAGER_USER, rep, List.of(skill)));

        var view = TenantContext.callAs(TENANT, () -> settings.settings(MANAGER_USER, rep));
        assertThat(view.get("shifts").toString()).contains("start=10:00").contains("end=19:00");
        assertThat(((List<?>) view.get("shifts"))).hasSize(3);
        assertThat(((List<?>) view.get("skills"))).hasSize(1);
    }

    @Test
    void overlappingOrBackwardsShiftsAreRefused() {
        rep = newRep();

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.replaceShifts(MANAGER_USER, rep,
                List.of(new Shift(2, "10:00", "14:00"), new Shift(2, "13:00", "18:00")))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("bad_shift");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.replaceShifts(MANAGER_USER, rep,
                List.of(new Shift(2, "18:00", "10:00")))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("bad_shift");
    }

    @Test
    void unknownSkillAndRepsCannotEditSettings() {
        rep = newRep();

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.replaceSkills(MANAGER_USER, rep, List.of(UUID.randomUUID()))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("unknown_skill");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.replaceShifts(REP_USER, rep, List.of())))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
    }
}
