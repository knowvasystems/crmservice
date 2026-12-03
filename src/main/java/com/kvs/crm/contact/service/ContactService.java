package com.kvs.crm.contact.service;

import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.repo.ContactRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

@Service
public class ContactService {

    private final ContactRepository contacts;

    public ContactService(ContactRepository contacts) {
        this.contacts = contacts;
    }

    /**
     * Finds the contact by phone (digits, as WhatsApp sends them), then by the business-scoped user ID, else creates it.
     * Keeps the profile name when the contact has none yet.
     */
    public Contact findOrCreate(String fromDigits, String waUserId, String profileName) {
        String digits = fromDigits == null ? "" : fromDigits.replaceAll("[^0-9]", "");
        Optional<Contact> found = Optional.empty();
        if (!digits.isEmpty()) {
            found = contacts.findFirstByPhoneNormalized(digits);
        }
        if (found.isEmpty() && waUserId != null && !waUserId.isBlank()) {
            found = contacts.findFirstByWaUserId(waUserId);
        }
        Contact contact = found.orElseGet(() -> new Contact(digits.isEmpty() ? "" : "+" + digits, blankToNull(waUserId), null));
        if (contact.getId() != null && contact.getWaUserId() == null && waUserId != null && !waUserId.isBlank()) {
            contact.setWaUserId(waUserId);
        }
        if ((contact.getName() == null || contact.getName().isBlank()) && profileName != null && !profileName.isBlank()) {
            contact.setName(profileName);
        }
        contact.setUpdatedAt(Instant.now());
        return contacts.save(contact);
    }

    /**
     * Records consent the first time the customer writes to us on WhatsApp. Later messages keep the first time. Calls
     * don't count: a phone call is not a written opt-in.
     */
    public void recordConsent(Contact contact, Instant at) {
        if (contact.getConsentAt() == null) {
            contact.setConsentAt(at);
            contacts.save(contact);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
