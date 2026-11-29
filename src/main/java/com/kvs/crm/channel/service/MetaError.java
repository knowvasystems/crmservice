package com.kvs.crm.channel.service;

/** What Meta said when a call failed: the step that failed, Meta's code and trace ID, and Meta's message. Never a token. */
public record MetaError(String step, Integer code, Integer subcode, String fbtraceId, String message) {
}
