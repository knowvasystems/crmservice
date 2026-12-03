package com.kvs.crm.contact;

import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.contact.service.ContactQueryService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The contacts view: who may see it, and the search and filters. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class ContactQueryServiceIT {

    @Autowired ContactQueryService contacts;
    @Autowired JdbcTemplate jdbc;

    private final UserRef manager = new UserRef(MANAGER, "MANAGER");
    private final UserRef rep = new UserRef(RAVI, "REP");
    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        tenantNumber(jdbc, "1472233762638906", true);
    }

    @Test
    void aRepCannotOpenTheContactsView() {
        assertThatThrownBy(() -> TenantRun(() -> contacts.list(rep, null, null, null)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManagerSeesAContactWithAConversationAtTheirBranchAndItsOpenLead() {
        String name = "Contact Zeta " + UUID.randomUUID();
        UUID contact = contactNamed(name, true);
        conversation(contact, MAIN_BRANCH);
        lead(jdbc, contact, "product-a");

        List<Map<String, Object>> found = TenantCall(() -> contacts.list(manager, name, null, null));

        assertThat(found).hasSize(1);
        assertThat(found.get(0).get("name")).isEqualTo(name);
        assertThat(found.get(0).get("openLeads")).isEqualTo(1);
        assertThat(found.get(0).get("branchNames")).isNotNull();
    }

    @Test
    void aContactWithNoConversationIsNotListedToAManager() {
        String name = "Contact Eta " + UUID.randomUUID();
        contactNamed(name, true);

        List<Map<String, Object>> found = TenantCall(() -> contacts.list(manager, name, null, null));

        assertThat(found).isEmpty();
    }

    @Test
    void theConsentFilterSplitsContactsByWhetherTheyHaveWrittenToUs() {
        String name = "Contact Theta " + UUID.randomUUID();
        UUID yes = contactNamed(name + " yes", true);
        UUID no = contactNamed(name + " no", false);
        conversation(yes, MAIN_BRANCH);
        conversation(no, MAIN_BRANCH);

        List<Map<String, Object>> consented = TenantCall(() -> contacts.list(admin, name, null, "yes"));
        List<Map<String, Object>> notConsented = TenantCall(() -> contacts.list(admin, name, null, "no"));

        assertThat(consented).extracting(m -> m.get("id")).containsExactly(yes);
        assertThat(notConsented).extracting(m -> m.get("id")).containsExactly(no);
    }

    @Test
    void aBadConsentFilterIsRefused() {
        assertThatThrownBy(() -> TenantCall(() -> contacts.list(admin, null, null, "maybe")))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aRepCannotOpenAContactDetail() {
        UUID contact = contactNamed("Contact Iota " + UUID.randomUUID(), true);
        conversation(contact, MAIN_BRANCH);

        assertThatThrownBy(() -> TenantRun(() -> contacts.detail(rep, contact)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManagerSeesTheConversationsOfAContactInTheirBranch() {
        UUID contact = contactNamed("Contact Kappa " + UUID.randomUUID(), true);
        conversation(contact, MAIN_BRANCH);

        Map<String, Object> detail = TenantCall(() -> contacts.detail(manager, contact));

        assertThat((List<?>) detail.get("conversations")).hasSize(1);
    }

    private UUID contactNamed(String name, boolean consented) {
        UUID id = contact(jdbc, nextPhone(), "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = ?, consent_at = " + (consented ? "now()" : "NULL") + " WHERE id = ?",
                name, id);
        return id;
    }

    private void conversation(UUID contact, UUID branch) {
        jdbc.update("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_message_at, last_message_text) "
                + "VALUES (?, ?, ?, now(), 'hello')", TENANT, contact, branch);
    }

    private static <T> T TenantCall(java.util.function.Supplier<T> call) {
        return com.kvs.core.tenancy.TenantContext.callAs(TENANT, call);
    }

    private static void TenantRun(Runnable call) {
        com.kvs.core.tenancy.TenantContext.runAs(TENANT, call);
    }
}
