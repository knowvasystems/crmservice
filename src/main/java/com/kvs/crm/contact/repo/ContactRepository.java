package com.kvs.crm.contact.repo;

import com.kvs.crm.contact.entity.Contact;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ContactRepository extends JpaRepository<Contact, UUID> {

    /** Phone digits only, as phone_normalized stores them (no plus sign) */
    Optional<Contact> findFirstByPhoneNormalized(String digits);

    Optional<Contact> findFirstByWaUserId(String waUserId);
}
