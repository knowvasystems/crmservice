package com.kvs.crm.routing.service;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** The eligibility and pick rules, without I/O, so each rule can be tested as a table. */
public final class RoutingPolicy {

    private RoutingPolicy() {
    }

    /** Reps who may take a lead right now, optionally requiring the lead's skills */
    public static List<RepLoad> eligible(List<RepLoad> reps, Set<UUID> exclude, String language, String product,
                                         boolean requireSkills) {
        return reps.stream()
                .filter(RepLoad::inShift)
                .filter(r -> !exclude.contains(r.userId()))
                .filter(RepLoad::underCapacity)
                .filter(RepLoad::underHourlyCap)
                .filter(r -> !requireSkills || r.hasSkills(language, product))
                .toList();
    }

    /** Lowest load first; then the rep assigned longest ago (never assigned counts as oldest); then user ID */
    public static Optional<RepLoad> pick(List<RepLoad> candidates) {
        return candidates.stream()
                .min(Comparator.comparingDouble(RepLoad::loadScore)
                        .thenComparing(RepLoad::lastAssignedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(RepLoad::userId));
    }

    /**
     * Skill matching first. If nobody has the skills and the lead asked for some, relax the skill rule: a language tag
     * must never leave a lead without an owner.
     */
    public static Optional<RepLoad> choose(List<RepLoad> reps, Set<UUID> exclude, String language, String product) {
        List<RepLoad> candidates = eligible(reps, exclude, language, product, true);
        if (candidates.isEmpty() && (language != null || product != null)) {
            candidates = eligible(reps, exclude, language, product, false);
        }
        return pick(candidates);
    }
}
