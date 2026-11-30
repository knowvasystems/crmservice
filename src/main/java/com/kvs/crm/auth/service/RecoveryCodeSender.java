package com.kvs.crm.auth.service;

/**
 * Delivers a password-recovery code to a user's phone. The production sender is WhatsApp (WhatsAppRecoveryCodeSender);
 * tests replace it, so no real message is sent from a test.
 */
public interface RecoveryCodeSender {

    /**
     * @param tenantId    the user's tenant, whose WhatsApp number sends the code
     * @param phoneDigits the recipient's number as digits only, the form WhatsApp expects
     * @param code        the 6-digit code
     * @throws RuntimeException when the code could not be sent
     */
    void send(String tenantId, String phoneDigits, String code);
}
