package com.kvs.crm.automation.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The bot's questions and button labels, and the product list it offers. An admin edits them on the Bot page.
 * The three language codes (en, hi, other) stay fixed, because replies are matched on them; only their labels change.
 * Products are the PRODUCT rows of the skill table: their codes are stored on the lead, so a rename keeps the code.
 */
@Service
public class BotSettingsService {

    /** WhatsApp caps a reply button's title at 20 characters and a list row's at 24. The body is capped at 1024. */
    static final int BUTTON_MAX = 20;
    static final int ROW_MAX = 24;
    static final int BODY_MAX = 1024;

    /** The texts the bot sends. Also the defaults before an admin saves anything. */
    public record Texts(String languageQuestion, String labelEnglish, String labelHindi, String labelOther, String productQuestion,
                        String branchQuestion, String afterHoursText) {
        public static final String DEFAULT_BRANCH_QUESTION = "Which branch would you like to visit?";
        /** {hours} is the tenant's hours in words, {opening} the next opening; the server fills them in */
        public static final String DEFAULT_AFTER_HOURS = "Thanks for your message! We are open {hours}. We will reply from {opening}.";
        public static final Texts DEFAULTS = new Texts("Hi! Which language would you like us to use?",
                "English", "Hindi", "Other", "Which product are you interested in?", DEFAULT_BRANCH_QUESTION, DEFAULT_AFTER_HOURS);

        /** Without an after-hours text (an older client): the default one is used */
        public Texts(String languageQuestion, String labelEnglish, String labelHindi, String labelOther, String productQuestion,
                     String branchQuestion) {
            this(languageQuestion, labelEnglish, labelHindi, labelOther, productQuestion, branchQuestion, DEFAULT_AFTER_HOURS);
        }

        /** Without a branch question either (an older client): the default one is used */
        public Texts(String languageQuestion, String labelEnglish, String labelHindi, String labelOther, String productQuestion) {
            this(languageQuestion, labelEnglish, labelHindi, labelOther, productQuestion, DEFAULT_BRANCH_QUESTION);
        }
    }

    public record Product(UUID id, String code, String label) {
    }

    public record ProductBody(String label) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public BotSettingsService(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /** The texts the bot uses now. The bot calls this itself, so it does not check who is asking. */
    public Texts current() {
        List<Texts> rows = jdbc.query(
                "SELECT language_question, label_english, label_hindi, label_other, product_question, branch_question, after_hours_text "
                        + "FROM bot_settings WHERE tenant_id = ?",
                (rs, i) -> new Texts(rs.getString("language_question"), rs.getString("label_english"), rs.getString("label_hindi"),
                        rs.getString("label_other"), rs.getString("product_question"),
                        orDefault(rs.getString("branch_question"), Texts.DEFAULT_BRANCH_QUESTION),
                        orDefault(rs.getString("after_hours_text"), Texts.DEFAULT_AFTER_HOURS)),
                tenant());
        return rows.isEmpty() ? Texts.DEFAULTS : rows.get(0);
    }

    public Texts texts(UserRef caller) {
        access.requireAdmin(caller);
        return current();
    }

    public Texts saveTexts(UserRef caller, Texts body) {
        access.requireAdmin(caller);
        if (body == null) {
            throw ApiException.badRequest("bot_text_required", "The bot texts are required");
        }
        Texts t = new Texts(
                clean(body.languageQuestion(), "The language question", BODY_MAX),
                clean(body.labelEnglish(), "The English button", BUTTON_MAX),
                clean(body.labelHindi(), "The Hindi button", BUTTON_MAX),
                clean(body.labelOther(), "The Other button", BUTTON_MAX),
                clean(body.productQuestion(), "The product question", BODY_MAX),
                body.branchQuestion() == null || body.branchQuestion().isBlank()
                        ? Texts.DEFAULT_BRANCH_QUESTION : clean(body.branchQuestion(), "The branch question", BODY_MAX),
                body.afterHoursText() == null || body.afterHoursText().isBlank()
                        ? Texts.DEFAULT_AFTER_HOURS : clean(body.afterHoursText(), "The after-hours reply", BODY_MAX));
        jdbc.update("INSERT INTO bot_settings (tenant_id, language_question, label_english, label_hindi, label_other, product_question, branch_question, after_hours_text, updated_at, updated_by) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET language_question = EXCLUDED.language_question, label_english = EXCLUDED.label_english, "
                        + "label_hindi = EXCLUDED.label_hindi, label_other = EXCLUDED.label_other, product_question = EXCLUDED.product_question, "
                        + "branch_question = EXCLUDED.branch_question, after_hours_text = EXCLUDED.after_hours_text, "
                        + "updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by",
                tenant(), t.languageQuestion(), t.labelEnglish(), t.labelHindi(), t.labelOther(), t.productQuestion(), t.branchQuestion(),
                t.afterHoursText(), Timestamp.from(clock.instant()), caller.id().toString());
        return t;
    }

    public List<Product> products(UserRef caller) {
        access.requireAdmin(caller);
        return jdbc.query("SELECT id, code, label FROM skill WHERE type = 'PRODUCT' ORDER BY label",
                (rs, i) -> new Product(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("label")));
    }

    public Product addProduct(UserRef caller, ProductBody body) {
        access.requireAdmin(caller);
        String label = productLabel(body);
        String code = freeCode(slug(label));
        UUID id = jdbc.queryForObject(
                "INSERT INTO skill (tenant_id, type, code, label) VALUES (?, 'PRODUCT', ?, ?) RETURNING id",
                UUID.class, tenant(), code, label);
        return new Product(id, code, label);
    }

    /** Renames a product. Its code stays, so leads already tagged with it still match. */
    public Product renameProduct(UserRef caller, UUID id, ProductBody body) {
        access.requireAdmin(caller);
        String label = productLabel(body);
        int changed = jdbc.update("UPDATE skill SET label = ? WHERE id = ? AND type = 'PRODUCT'", label, id);
        if (changed == 0) {
            throw ApiException.notFound();
        }
        return new Product(id, jdbc.queryForObject("SELECT code FROM skill WHERE id = ?", String.class, id), label);
    }

    /** Deletes a product that no rep is set up for. Leads already tagged with it keep their product text. */
    public void deleteProduct(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        List<String> reps = jdbc.queryForList("SELECT u.name FROM rep_skill rs JOIN common.users u ON u.id = rs.user_id "
                + "WHERE rs.skill_id = ? ORDER BY u.name", String.class, id);
        if (!reps.isEmpty()) {
            throw ApiException.conflict("product_in_use", "Still set up for this product: " + String.join(", ", reps)
                    + ". Take it off them on the Team page first.");
        }
        if (jdbc.update("DELETE FROM skill WHERE id = ? AND type = 'PRODUCT'", id) == 0) {
            throw ApiException.notFound();
        }
    }

    private String productLabel(ProductBody body) {
        String label = body == null ? null : body.label() == null ? null : body.label().trim();
        if (label == null || label.isEmpty() || label.length() > ROW_MAX) {
            throw ApiException.badRequest("product_label", "A product name is 1 to " + ROW_MAX + " characters");
        }
        return label;
    }

    private String freeCode(String base) {
        String code = base;
        int n = 2;
        while (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM skill WHERE type = 'PRODUCT' AND code = ?)", Boolean.class, code))) {
            code = base + "-" + n++;
        }
        return code;
    }

    /** A code from a name: lower case letters and digits, joined by hyphens. Hindi-only names fall back to "product". */
    static String slug(String label) {
        String s = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "product" : s;
    }

    /** The saved text, or the built-in one when none was saved (NULL in the table) */
    private static String orDefault(String saved, String builtIn) {
        return saved == null ? builtIn : saved;
    }

    private static String clean(String value, String what, int max) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty()) {
            throw ApiException.badRequest("bot_text_required", what + " can't be empty");
        }
        if (v.length() > max) {
            throw ApiException.badRequest("bot_text_too_long", what + " is at most " + max + " characters");
        }
        return v;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
