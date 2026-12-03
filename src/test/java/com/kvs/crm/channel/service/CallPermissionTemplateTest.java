package com.kvs.crm.channel.service;

import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A call-permission template (plan 11): Meta's call_permission_request component, never with quick-reply buttons */
class CallPermissionTemplateTest {

    private final TemplateService service = new TemplateService(null, null, null, null, null, null);

    private static TemplateService.Template template(boolean callPermission, List<String> buttons) {
        return new TemplateService.Template(null, "1", null, "call_permission_hi", "hi", "UTILITY", null,
                "क्या हम आपको कॉल कर सकते हैं?", null, List.of(), "DRAFT", null, true, null, buttons, callPermission);
    }

    @Test
    void theComponentIsAddedAfterTheBody() {
        List<Map<String, Object>> components = service.components(template(true, List.of()));

        assertThat(components).extracting(c -> c.get("type")).containsExactly("BODY", "call_permission_request");
    }

    @Test
    void anOrdinaryTemplateHasNoCallPermissionComponent() {
        assertThat(service.components(template(false, List.of())))
                .extracting(c -> c.get("type")).doesNotContain("call_permission_request");
    }

    @Test
    void quickRepliesAreRefusedOnACallPermissionTemplate() {
        assertThatThrownBy(() -> TemplateService.validateCallPermission(true, List.of("हाँ")))
                .isInstanceOf(ApiException.class);
        assertThat(TemplateService.validateCallPermission(null, List.of("हाँ"))).isFalse();
        assertThat(TemplateService.validateCallPermission(true, List.of())).isTrue();
    }
}
