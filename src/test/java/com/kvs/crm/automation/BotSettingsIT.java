package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.BotSettingsService;
import com.kvs.crm.automation.service.BotSettingsService.Product;
import com.kvs.crm.automation.service.BotSettingsService.ProductBody;
import com.kvs.crm.automation.service.BotSettingsService.Texts;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Bot page: the bot's texts and product list, on the real test database. Only admins may change them. */
@SpringBootTest
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(com.kvs.crm.TestClockConfig.class)
class BotSettingsIT {

    static final String TENANT = "b7e2c0a4-6f1d-4a3e-9c5b-0a0c0ac0ffee";
    static final String SCHEMA = "acmedata";
    static final UserRef ADMIN = new UserRef(UUID.fromString("a0000000-0000-4000-8000-000000000001"), "ADMIN");
    static final UserRef REP = new UserRef(com.kvs.crm.routing.RoutingFixtures.RAVI, "REP");

    @Autowired BotSettingsService settings;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM " + SCHEMA + ".bot_settings");
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_skill WHERE skill_id IN (SELECT id FROM " + SCHEMA + ".skill WHERE type = 'PRODUCT' AND code LIKE 'test-%')");
        jdbc.update("DELETE FROM " + SCHEMA + ".skill WHERE type = 'PRODUCT' AND code LIKE 'test-%'");
    }

    private static <T> T asTenant(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    @Test
    void theBuiltInTextsApplyUntilAnAdminSavesSome() {
        assertThat(asTenant(() -> settings.texts(ADMIN))).isEqualTo(Texts.DEFAULTS);

        Texts saved = new Texts("Welcome! Which language?", "English", "Hindi", "Something else", "Which product?");
        asTenant(() -> settings.saveTexts(ADMIN, saved));
        assertThat(asTenant(() -> settings.texts(ADMIN))).isEqualTo(saved);
    }

    @Test
    void theAfterHoursReplyIsSavedAndABlankOneGoesBackToTheBuiltIn() {
        Texts saved = new Texts("Hi!", "English", "Hindi", "Other", "Which product?", "Which branch?", "We are closed. Open {hours}, back {opening}.");
        asTenant(() -> settings.saveTexts(ADMIN, saved));
        assertThat(asTenant(() -> settings.texts(ADMIN)).afterHoursText()).isEqualTo("We are closed. Open {hours}, back {opening}.");

        // Blank is not saved as blank: the built-in reply is used again
        asTenant(() -> settings.saveTexts(ADMIN, new Texts("Hi!", "English", "Hindi", "Other", "Which product?", "Which branch?", " ")));
        assertThat(asTenant(() -> settings.texts(ADMIN)).afterHoursText()).isEqualTo(Texts.DEFAULT_AFTER_HOURS);
    }

    @Test
    void repsCannotReadOrChangeTheTexts() {
        assertThatThrownBy(() -> asTenant(() -> settings.texts(REP)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("admins_only");
        assertThatThrownBy(() -> asTenant(() -> settings.saveTexts(REP, Texts.DEFAULTS)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void emptyAndOverlongTextsAreRefused() {
        assertThatThrownBy(() -> asTenant(() -> settings.saveTexts(ADMIN,
                new Texts("  ", "English", "Hindi", "Other", "Which product?"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("bot_text_required");
        // WhatsApp caps a reply button's title at 20 characters
        assertThatThrownBy(() -> asTenant(() -> settings.saveTexts(ADMIN,
                new Texts("Which language?", "English", "A label that is far too long", "Other", "Which product?"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("bot_text_too_long");
    }

    @Test
    void productsAreAddedRenamedAndKeepTheirCode() {
        Product added = asTenant(() -> settings.addProduct(ADMIN, new ProductBody("Test Plan Gold")));
        assertThat(added.code()).isEqualTo("test-plan-gold");

        Product renamed = asTenant(() -> settings.renameProduct(ADMIN, added.id(), new ProductBody("Gold Plan")));
        assertThat(renamed.code()).isEqualTo("test-plan-gold");
        assertThat(renamed.label()).isEqualTo("Gold Plan");

        // a second product with the same name gets a new code, not the same one
        Product again = asTenant(() -> settings.addProduct(ADMIN, new ProductBody("Test Plan Gold")));
        assertThat(again.code()).isEqualTo("test-plan-gold-2");
    }

    @Test
    void aProductARepIsSetUpForCannotBeDeleted() {
        Product p = asTenant(() -> settings.addProduct(ADMIN, new ProductBody("Test Plan Silver")));
        jdbc.update("INSERT INTO " + SCHEMA + ".rep_skill (user_id, skill_id, tenant_id) VALUES (?, ?, ?)",
                com.kvs.crm.routing.RoutingFixtures.RAVI, p.id(), TENANT);

        assertThatThrownBy(() -> asTenant(() -> { settings.deleteProduct(ADMIN, p.id()); return null; }))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("product_in_use");

        jdbc.update("DELETE FROM " + SCHEMA + ".rep_skill WHERE skill_id = ?", p.id());
        asTenant(() -> { settings.deleteProduct(ADMIN, p.id()); return null; });
        assertThat(asTenant(() -> settings.products(ADMIN)).stream().map(Product::id)).doesNotContain(p.id());
    }

    @Test
    void productNamesOverTheRowLimitAreRefused() {
        assertThatThrownBy(() -> asTenant(() -> settings.addProduct(ADMIN, new ProductBody("x".repeat(24 + 1)))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("product_label");
    }
}
