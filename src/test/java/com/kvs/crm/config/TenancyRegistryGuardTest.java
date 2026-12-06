package com.kvs.crm.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The startup check on the tenant list (docs/plans/18-second-tenant.md, S3). Plain unit test: no database. */
class TenancyRegistryGuardTest {

    static final String A = "b7e2c0a4-6f1d-4a3e-9c5b-0a0c0ac0ffee";
    static final String B = "b0000000-0000-4000-8000-0000000000b2";

    private static Map<String, String> map(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m;
    }

    @Test
    void aMappedTenantIsFineWhetherOrNotTheRegistryAgrees() {
        // No row, a row that is not ACTIVE, or a row with the same schema: the router holds the map's schema in every case
        assertThatCode(() -> TenancyRegistryGuard.check(map(A, "raghavandata"), map(A, "raghavandata"))).doesNotThrowAnyException();
    }

    @Test
    void aRegistryTenantThatIsNotInTheMapIsFine() {
        assertThatCode(() -> TenancyRegistryGuard.check(map(A, "raghavandata"), map(A, "raghavandata", B, "betadata")))
                .doesNotThrowAnyException();
    }

    @Test
    void aRowThatNamesAnotherSchemaThanTheMapStopsTheService() {
        // The registry wins in ms-core, so `routed` already holds the row's schema
        assertThatThrownBy(() -> TenancyRegistryGuard.check(map(A, "raghavandata"), map(A, "acmedata")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(A)
                .hasMessageContaining("raghavandata")
                .hasMessageContaining("acmedata")
                .hasMessageContaining("registry wins");
    }

    @Test
    void twoTenantsOnOneSchemaStopTheService() {
        assertThatThrownBy(() -> TenancyRegistryGuard.check(map(A, "raghavandata"), map(A, "raghavandata", B, "raghavandata")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(A)
                .hasMessageContaining(B)
                .hasMessageContaining("share schema 'raghavandata'");
    }

    @Test
    void everyProblemIsNamedInOneMessage() {
        assertThatThrownBy(() -> TenancyRegistryGuard.check(map(A, "raghavandata"), map(A, "betadata", B, "betadata")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KVS_TENANCY_SCHEMA_MAP says schema 'raghavandata'")
                .hasMessageContaining("would share schema 'betadata'");
    }
}
