package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * The flow engine's decisions that need no database (plan 16): which text a customer reads, what happens to a reply
 * that matches no option, and how a condition compares. Kept apart so they are unit-tested on their own.
 */
public final class FlowLogic {

    private FlowLogic() {
    }

    /** What to do with a reply that matches none of the options of the step the customer is on */
    public enum Fallback { REPROMPT, ROUTE, END, IGNORE }

    /**
     * A flow's fallback policy. onUnknownReply: REPROMPT (ask again up to maxReprompts times, then onExhaust), ROUTE,
     * END or IGNORE. timeoutMinutes: how long a waiting step waits before the lead is routed.
     */
    public record Policy(String onUnknownReply, int maxReprompts, int timeoutMinutes, String onExhaust) {

        public static final Policy DEFAULT = new Policy("REPROMPT", 2, 2, "ROUTE");

        /** Reads the stored JSON, filling anything missing or wrong with the defaults, so an odd row never stops a run */
        public static Policy of(JsonNode node) {
            if (node == null || !node.isObject()) {
                return DEFAULT;
            }
            String unknown = upper(node.path("onUnknownReply").asText(""));
            String exhaust = upper(node.path("onExhaust").asText(""));
            int reprompts = node.path("maxReprompts").isInt() ? node.path("maxReprompts").asInt() : DEFAULT.maxReprompts();
            int timeout = node.path("timeoutMinutes").isInt() ? node.path("timeoutMinutes").asInt() : DEFAULT.timeoutMinutes();
            return new Policy(
                    switch (unknown) {
                        case "REPROMPT", "ROUTE", "END", "IGNORE" -> unknown;
                        default -> DEFAULT.onUnknownReply();
                    },
                    Math.max(0, Math.min(reprompts, 5)),
                    Math.max(1, Math.min(timeout, 24 * 60)),
                    "END".equals(exhaust) ? "END" : "ROUTE");
        }
    }

    /** The action for a reply that matched nothing, given how many times this step was already asked again */
    public static Fallback decide(Policy policy, int repromptsSoFar) {
        return switch (policy.onUnknownReply()) {
            case "IGNORE" -> Fallback.IGNORE;
            case "ROUTE" -> Fallback.ROUTE;
            case "END" -> Fallback.END;
            default -> repromptsSoFar < policy.maxReprompts() ? Fallback.REPROMPT
                    : "END".equals(policy.onExhaust()) ? Fallback.END : Fallback.ROUTE;
        };
    }

    /**
     * The text in the customer's language. A text is either a plain string or {"en": …, "hi": …}; Hindi is used for a
     * Hindi customer when it is filled, otherwise English.
     */
    public static String text(JsonNode value, String language) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isTextual()) {
            return value.asText();
        }
        String hi = value.path("hi").asText("");
        if ("hi".equals(language) && !hi.isBlank()) {
            return hi;
        }
        String en = value.path("en").asText("");
        return en.isBlank() ? hi : en;
    }

    /** Compares a value for a condition step: equals, not_equals, present, absent, gte (numbers) */
    public static boolean compare(String operator, String actual, String expected) {
        String op = operator == null ? "equals" : operator.toLowerCase(Locale.ROOT);
        return switch (op) {
            case "present" -> actual != null && !actual.isBlank();
            case "absent" -> actual == null || actual.isBlank();
            case "not_equals" -> !same(actual, expected);
            case "gte" -> number(actual).compareTo(number(expected)) >= 0;
            default -> same(actual, expected);
        };
    }

    /** Shortens a label to Meta's limit (20 for a button, 24 for a list row) */
    public static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean same(String a, String b) {
        return (a == null ? "" : a.trim()).equalsIgnoreCase(b == null ? "" : b.trim());
    }

    private static BigDecimal number(String s) {
        try {
            return new BigDecimal(s == null ? "0" : s.trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static String upper(String s) {
        return s == null ? "" : s.toUpperCase(Locale.ROOT);
    }
}
