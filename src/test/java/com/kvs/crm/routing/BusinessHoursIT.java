package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.routing.service.BusinessHoursService;
import com.kvs.crm.routing.service.BusinessHoursService.Day;
import com.kvs.crm.routing.service.BusinessHoursService.Hours;
import com.kvs.crm.routing.service.BusinessHoursService.SaveRequest;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The tenant's business hours (docs/plans/18-second-tenant.md, S4): a new tenant has Monday to Saturday 10:00-19:00; an admin
 * changes them in Settings and routing follows at once; managers and reps can read but not change; bad input saves nothing;
 * a table with no open day is read as the defaults. Runs against wacrm_test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BusinessHoursIT {

    static final String URL = "/api/v1/routing/business-hours";
    static final Instant MON_11 = Instant.parse("2026-12-07T05:30:00Z");     // Monday 11:00 IST
    static final Instant SAT_15 = Instant.parse("2026-12-05T09:30:00Z");     // Saturday 15:00 IST
    static final Instant WED_11 = Instant.parse("2026-12-09T05:30:00Z");     // Wednesday 11:00 IST

    @Autowired BusinessHoursService service;
    @Autowired BusinessHours hours;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;

    UserRef admin;
    UserRef manager;
    UserRef rep;

    @BeforeEach
    void startClean() {
        restoreDefaults();
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        manager = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'manager@test'", UUID.class), "MANAGER");
        rep = new UserRef(RAVI, "REP");
    }

    @AfterEach
    void leaveTheDefaults() {
        restoreDefaults();
    }

    private void restoreDefaults() {
        jdbc.update("DELETE FROM acmedata.business_hours");
        jdbc.update("INSERT INTO acmedata.business_hours (day_of_week, open_time, close_time) VALUES "
                + "(1,'10:00','19:00'),(2,'10:00','19:00'),(3,'10:00','19:00'),(4,'10:00','19:00'),(5,'10:00','19:00'),(6,'10:00','19:00'),(7,NULL,NULL)");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'business_hours'");
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(code));
    }

    /** The default week with the given days replaced */
    private static SaveRequest week(Day... replace) {
        List<Day> days = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(d == 7 ? new Day(7, null, null) : new Day(d, "10:00", "19:00"));
        }
        for (Day r : replace) {
            days.set(r.dayOfWeek() - 1, r);
        }
        return new SaveRequest(days);
    }

    /** The default week with the day in position {@code index} (0 = first sent) replaced by whatever is given, even a wrong day number */
    private static SaveRequest withSlot(int index, Day replacement) {
        List<Day> days = new ArrayList<>(week().days());
        days.set(index, replacement);
        return new SaveRequest(days);
    }

    @Test
    void aNewTenantIsOpenMondayToSaturdayTenToSeven() {
        Hours view = inTenant(service::view);

        assertThat(view.days()).hasSize(7);
        assertThat(view.days().subList(0, 6)).allSatisfy(d -> {
            assertThat(d.open()).isEqualTo("10:00");
            assertThat(d.close()).isEqualTo("19:00");
        });
        assertThat(view.days().get(6)).isEqualTo(new Day(7, null, null));
        assertThat(view.text()).isEqualTo("Mon to Sat, 10:00 AM to 7:00 PM IST");
        assertThat(view.zone()).isEqualTo("Asia/Kolkata");
        assertThat(inTenant(() -> hours.isOpen(MON_11))).isTrue();
        assertThat(inTenant(() -> hours.isOpen(SAT_15))).isTrue();
    }

    @Test
    void anAdminChangesTheHoursAndRoutingFollowsAtOnce() {
        Hours saved = inTenant(() -> service.save(admin, week(new Day(6, "10:00", "14:00"), new Day(3, null, null))));

        assertThat(saved.text()).isEqualTo("Mon to Tue, 10:00 AM to 7:00 PM; Thu to Fri, 10:00 AM to 7:00 PM; Sat, 10:00 AM to 2:00 PM IST");
        // Saturday 15:00 is now closed, and the next opening is Monday 10:00 IST
        assertThat(inTenant(() -> hours.isOpen(SAT_15))).isFalse();
        assertThat(inTenant(() -> hours.nextOpening(SAT_15))).isEqualTo(Instant.parse("2026-12-07T04:30:00Z"));
        assertThat(inTenant(() -> hours.slaDeadline(SAT_15))).isEqualTo(Instant.parse("2026-12-07T04:35:00Z"));
        // Wednesday is closed all day: the SLA clock waits for Thursday
        assertThat(inTenant(() -> hours.isOpen(WED_11))).isFalse();
        assertThat(inTenant(() -> hours.nextOpening(WED_11))).isEqualTo(Instant.parse("2026-12-10T04:30:00Z"));

        assertThat(jdbc.queryForObject("SELECT updated_by FROM acmedata.business_hours WHERE day_of_week = 6", UUID.class)).isEqualTo(admin.id());
        assertThat(jdbc.queryForObject("SELECT fields::text FROM acmedata.settings_audit WHERE area = 'business_hours'", String.class))
                .isEqualTo("{wed,sat}");
        assertThat(jdbc.queryForObject("SELECT changed_by FROM acmedata.settings_audit WHERE area = 'business_hours'", UUID.class))
                .isEqualTo(admin.id());
    }

    @Test
    void savingTheSameHoursAgainChangesAndLogsNothing() {
        inTenant(() -> service.save(admin, week()));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'business_hours'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.business_hours WHERE updated_by IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    void onlyAnAdminSavesAndManagersAndRepsRead() {
        assertCode(() -> inTenant(() -> service.save(manager, week(new Day(6, "10:00", "14:00")))), "admins_only");
        assertCode(() -> inTenant(() -> service.save(rep, week(new Day(6, "10:00", "14:00")))), "admins_only");
        assertThat(jdbc.queryForObject("SELECT close_time::text FROM acmedata.business_hours WHERE day_of_week = 6", String.class))
                .isEqualTo("19:00:00");
        assertThat(inTenant(service::view).days()).hasSize(7);   // reading needs no role
    }

    @Test
    void badInputIsRefusedAndNothingIsSaved() {
        assertCode(() -> inTenant(() -> service.save(admin, null)), "days_required");
        assertCode(() -> inTenant(() -> service.save(admin, new SaveRequest(List.of(new Day(1, "10:00", "19:00"))))), "days_required");
        // The same day twice (Saturday sent in Sunday's place), and a day outside 1 to 7
        assertCode(() -> inTenant(() -> service.save(admin, withSlot(6, new Day(6, "10:00", "14:00")))), "bad_day");
        assertCode(() -> inTenant(() -> service.save(admin, withSlot(0, new Day(8, "10:00", "19:00")))), "bad_day");
        assertCode(() -> inTenant(() -> service.save(admin, withSlot(0, new Day(0, "10:00", "19:00")))), "bad_day");
        // Times: not a time, one missing, close not after open, 24:00
        assertCode(() -> inTenant(() -> service.save(admin, week(new Day(2, "9am", "19:00")))), "bad_time");
        assertCode(() -> inTenant(() -> service.save(admin, week(new Day(2, "10:00", null)))), "bad_time");
        assertCode(() -> inTenant(() -> service.save(admin, week(new Day(2, "10:00", "24:00")))), "bad_time");
        assertCode(() -> inTenant(() -> service.save(admin, week(new Day(2, "19:00", "10:00")))), "hours_out_of_order");
        assertCode(() -> inTenant(() -> service.save(admin, week(new Day(2, "10:00", "10:00")))), "hours_out_of_order");
        // Every day closed
        assertCode(() -> inTenant(() -> service.save(admin, new SaveRequest(List.of(new Day(1, null, null), new Day(2, null, null),
                new Day(3, null, null), new Day(4, null, null), new Day(5, null, null), new Day(6, null, null), new Day(7, null, null))))),
                "no_open_day");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.business_hours WHERE open_time = time '10:00' AND close_time = time '19:00'",
                Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'business_hours'", Integer.class)).isZero();
    }

    @Test
    void theDatabaseRefusesWhatTheServiceWouldNot() {
        assertThatThrownBy(() -> jdbc.update("UPDATE acmedata.business_hours SET open_time = '19:00', close_time = '10:00' WHERE day_of_week = 1"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE acmedata.business_hours SET open_time = '10:00', close_time = NULL WHERE day_of_week = 1"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE acmedata.business_hours SET close_time = '24:00' WHERE day_of_week = 1"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO acmedata.business_hours (day_of_week) VALUES (8)"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void aTableWithNoOpenDayIsReadAsTheDefaultsSoRoutingNeverStops() {
        jdbc.update("UPDATE acmedata.business_hours SET open_time = NULL, close_time = NULL");

        assertThat(inTenant(hours::week)).isEqualTo(BusinessHours.Week.defaults());
        assertThat(inTenant(() -> hours.isOpen(MON_11))).isTrue();
        assertThat(inTenant(() -> hours.slaDeadline(SAT_15.plusSeconds(4 * 3600)))).isNotNull();   // Saturday 19:00 IST: no exception
    }

    @Test
    void aDayWithNoRowIsClosed() {
        jdbc.update("DELETE FROM acmedata.business_hours WHERE day_of_week = 6");

        assertThat(inTenant(() -> hours.isOpen(SAT_15))).isFalse();
        assertThat(inTenant(() -> hours.isOpen(MON_11))).isTrue();
        assertThat(inTenant(service::view).days().get(5)).isEqualTo(new Day(6, null, null));
    }

    private HttpEntity<String> request(String email, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(json, headers);
    }

    @Test
    void theApiSavesAndReadsOverHttpAndRefusesARepAndABadBody() {
        String body = "{\"days\":[{\"dayOfWeek\":1,\"open\":\"09:00\",\"close\":\"18:00\"},{\"dayOfWeek\":2,\"open\":\"09:00\",\"close\":\"18:00\"},"
                + "{\"dayOfWeek\":3,\"open\":\"09:00\",\"close\":\"18:00\"},{\"dayOfWeek\":4,\"open\":\"09:00\",\"close\":\"18:00\"},"
                + "{\"dayOfWeek\":5,\"open\":\"09:00\",\"close\":\"18:00\"},{\"dayOfWeek\":6,\"open\":null,\"close\":null},{\"dayOfWeek\":7,\"open\":null,\"close\":null}]}";

        ResponseEntity<String> refused = rest.exchange(URL, HttpMethod.PUT, request("rep1@test", body), String.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> saved = rest.exchange(URL, HttpMethod.PUT, request("admin@test", body), String.class);
        assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).contains("Mon to Fri, 9:00 AM to 6:00 PM IST");

        ResponseEntity<String> read = rest.exchange(URL, HttpMethod.GET, request("rep1@test", null), String.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).contains("\"dayOfWeek\":6", "Mon to Fri, 9:00 AM to 6:00 PM IST", "Asia/Kolkata");

        ResponseEntity<String> bad = rest.exchange(URL, HttpMethod.PUT, request("admin@test", "{\"days\":[]}"), String.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bad.getBody()).contains("days_required");
    }
}
