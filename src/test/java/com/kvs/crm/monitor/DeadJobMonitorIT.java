package com.kvs.crm.monitor;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.SCHEMA;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/** A DEAD job raises one alert for the managers, however many times the check runs */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class DeadJobMonitorIT {

    static final String JOB_TYPE = "test.dead-job";

    @Autowired DeadJobMonitor monitor;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM " + SCHEMA + ".job WHERE job_type = ?", JOB_TYPE);
        jdbc.update("DELETE FROM " + SCHEMA + ".alert WHERE message LIKE ?", "Background job " + JOB_TYPE + "%");
    }

    @Test
    void aDeadJobIsAlertedOnceAndTheAlertNamesTheJob() {
        UUID jobId = UUID.randomUUID();
        jdbc.update("INSERT INTO " + SCHEMA + ".job (job_id, tenant_id, job_type, status, attempts, max_attempts, run_after, "
                + "created_at, updated_at, last_error) VALUES (?, ?, ?, 'DEAD', 5, 5, now(), now(), now(), ?)",
                jobId, TENANT, JOB_TYPE, "boom");

        int first = TenantContext.callAs(TENANT, () -> monitor.alertNewDeadJobs(TestClockConfig.MONDAY_11_IST));
        int second = TenantContext.callAs(TENANT, () -> monitor.alertNewDeadJobs(TestClockConfig.MONDAY_11_IST));

        assertThat(first).isEqualTo(1);
        assertThat(second).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE type = 'INTEGRATION_ERROR' AND message LIKE ?",
                Integer.class, "%" + jobId + "%")).isEqualTo(1);
    }
}
