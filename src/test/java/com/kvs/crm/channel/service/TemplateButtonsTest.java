package com.kvs.crm.channel.service;

import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The quick-reply button rules of a template (plan 14): trimmed, at most 3, each at most 25 characters, no repeats */
class TemplateButtonsTest {

    @Test
    void blanksAreDroppedAndTextsTrimmed() {
        assertThat(TemplateService.validateButtons(List.of(" हाँ ", "", "  ", "नहीं")))
                .containsExactly("हाँ", "नहीं");
    }

    @Test
    void nullMeansNoButtons() {
        assertThat(TemplateService.validateButtons(null)).isEmpty();
    }

    @Test
    void moreThanThreeButtonsIsRefused() {
        assertThatThrownBy(() -> TemplateService.validateButtons(List.of("a", "b", "c", "d")))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aButtonOverTwentyFiveCharactersIsRefused() {
        assertThatThrownBy(() -> TemplateService.validateButtons(List.of("x".repeat(26))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void twoButtonsWithTheSameTextAreRefused() {
        assertThatThrownBy(() -> TemplateService.validateButtons(List.of("हाँ", " हाँ ")))
                .isInstanceOf(ApiException.class);
    }
}
