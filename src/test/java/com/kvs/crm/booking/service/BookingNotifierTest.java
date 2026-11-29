package com.kvs.crm.booking.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BookingNotifierTest {

    @Test
    void theConfirmationTextInsideTheWindowCarriesTheSameParametersAsTheTemplate() {
        String text = BookingNotifier.freeForm("appointment_confirmation",
                List.of("Anupriya", "Dr Anjali Mehta", "Mon 30 Nov 12:15 PM", "Main branch"));

        assertThat(text).isEqualTo("Hi Anupriya, your appointment with Dr Anjali Mehta is booked for Mon 30 Nov 12:15 PM. Branch: Main branch.");
    }

    @Test
    void reminderAndCancelTextsUseTheirTemplateWording() {
        assertThat(BookingNotifier.freeForm("appointment_reminder", List.of("Anupriya", "Dr X", "Tue 1 Dec 10:00 AM")))
                .isEqualTo("Hi Anupriya, a reminder of your appointment with Dr X on Tue 1 Dec 10:00 AM. Please arrive 10 minutes early.");
        assertThat(BookingNotifier.freeForm("appointment_cancelled", List.of("Anupriya", "Dr X", "Tue 1 Dec 10:00 AM")))
                .isEqualTo("Hi Anupriya, your appointment with Dr X on Tue 1 Dec 10:00 AM is cancelled. Reply here to book another time.");
    }

    @Test
    void anUnknownTemplateHasNoFreeFormText() {
        assertThatThrownBy(() -> BookingNotifier.freeForm("appointment_missed", List.of("a", "b")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
