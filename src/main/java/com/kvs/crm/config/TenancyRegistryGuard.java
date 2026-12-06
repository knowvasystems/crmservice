package com.kvs.crm.config;

import com.kvs.core.tenancy.TenancyProperties;
import com.kvs.core.tenancy.TenantSchemaResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stops the service at startup when the tenant list it would route by is wrong (docs/plans/18-second-tenant.md, S3).
 *
 * <p>With {@code kvs.tenancy.registry=db}, ms-core merges the rows of common.tenant_schemas into the tenants named in
 * {@code KVS_TENANCY_SCHEMA_MAP}, and where both name a tenant <b>the registry wins</b>. If a row and the map disagree about
 * a tenant's schema, that tenant's requests would silently go to the wrong schema. If two tenants end up with one schema,
 * one would read the other's data. Neither can be allowed to run, so the service refuses to start and says which tenant.</p>
 *
 * <p>It runs once, after the first registry load. A tenant added later is checked by the database (a schema name is unique in
 * common.tenant_schemas, and onboard-tenant.ps1 refuses a schema that already exists).</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "kvs.tenancy", name = "registry", havingValue = "db")
public class TenancyRegistryGuard implements ApplicationRunner {

    private final TenancyProperties properties;
    private final TenantSchemaResolver resolver;

    public TenancyRegistryGuard(TenancyProperties properties, TenantSchemaResolver resolver) {
        this.properties = properties;
        this.resolver = resolver;
    }

    @Override
    public void run(ApplicationArguments args) {
        check(properties.schemas(), resolver.schemas());
        log.info("Tenant registry checked: {} tenant(s) routed", resolver.schemas().size());
    }

    /**
     * @param configured the tenants of KVS_TENANCY_SCHEMA_MAP (tenant id to schema)
     * @param routed     the tenants the router uses now: the configured ones overlaid by the registry
     * @throws IllegalStateException when a configured tenant is routed to another schema, or two tenants share a schema
     */
    static void check(Map<String, String> configured, Map<String, String> routed) {
        List<String> problems = new ArrayList<>();
        configured.forEach((tenant, schema) -> {
            String routedTo = routed.get(tenant);
            if (routedTo != null && !routedTo.equals(schema)) {
                problems.add("tenant " + tenant + ": KVS_TENANCY_SCHEMA_MAP says schema '" + schema
                        + "' but common.tenant_schemas says '" + routedTo + "', and the registry wins");
            }
        });
        Map<String, String> ownerOfSchema = new HashMap<>();
        routed.forEach((tenant, schema) -> {
            String other = ownerOfSchema.putIfAbsent(schema, tenant);
            if (other != null) {
                problems.add("tenants " + other + " and " + tenant + " would share schema '" + schema + "'");
            }
        });
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The tenant list is inconsistent, so the service will not start: "
                    + String.join("; ", problems) + ". Correct the common.tenant_schemas row or KVS_TENANCY_SCHEMA_MAP, then start again.");
        }
    }
}
