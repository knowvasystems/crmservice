package com.kvs.crm.booking.service;

import com.kvs.crm.sales.service.LeadLost;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * When a lead is marked Lost, its live appointments are cancelled and the customer is told. It runs after the Lost
 * change has committed, so a failure here never undoes the Lost mark; it is logged instead.
 */
@Component
public class LostLeadListener {

    private static final Logger log = LoggerFactory.getLogger(LostLeadListener.class);

    private final AppointmentService appointments;

    public LostLeadListener(AppointmentService appointments) {
        this.appointments = appointments;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onLeadLost(LeadLost event) {
        try {
            appointments.cancelForLostLead(event.dealId());
        } catch (RuntimeException e) {
            log.error("Could not cancel the appointments of lost lead {}: {}", event.dealId(), e.getClass().getSimpleName());
        }
    }
}
