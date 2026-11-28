package com.kvs.crm.routing;

import com.kvs.crm.routing.service.RepLoad;
import com.kvs.crm.routing.service.RoutingPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The routing test table from docs/plans/04-routing-engine.md, for the rules that need no database */
class RoutingPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-07T05:30:00Z");
    private static final UUID A = UUID.fromString("a1000000-0000-4000-8000-000000000011");
    private static final UUID B = UUID.fromString("a1000000-0000-4000-8000-000000000012");
    private static final UUID C = UUID.fromString("a1000000-0000-4000-8000-000000000013");
    private static final UUID D = UUID.fromString("a1000000-0000-4000-8000-000000000014");

    /** A rep with max 30 leads and the given weight. Hourly cap 8 unless stated. */
    private static RepLoad rep(UUID id, String weight, int active, int newLastHour, Instant lastAssigned,
                               Set<String> skills, boolean inShift) {
        return new RepLoad(id, 30, new BigDecimal(weight), active, newLastHour, 8, lastAssigned, skills, inShift);
    }

    private static RepLoad rep(UUID id, int active) {
        return rep(id, "1.00", active, 0, null, Set.of(), true);
    }

    private static UUID pick(List<RepLoad> reps, Set<UUID> exclude, String language, String product) {
        return RoutingPolicy.choose(reps, exclude, language, product).map(RepLoad::userId).orElse(null);
    }

    @Test
    void case1_lowestLoadWins_capacityIsMaxTimesWeight() {
        // A 10/30, B 5/30, C 5/15 (weight 0.5, so 0.33), D 20/30
        List<RepLoad> reps = List.of(rep(A, 10), rep(B, 5), rep(C, "0.50", 5, 0, null, Set.of(), true), rep(D, 20));
        assertThat(pick(reps, Set.of(), null, null)).isEqualTo(B);
    }

    @Test
    void case2_tieGoesToTheRepNeverAssigned() {
        List<RepLoad> reps = List.of(
                rep(A, "1.00", 0, 0, NOW.minus(Duration.ofHours(1)), Set.of(), true),
                rep(B, "1.00", 0, 0, null, Set.of(), true));
        assertThat(pick(reps, Set.of(), null, null)).isEqualTo(B);
    }

    @Test
    void case5_tiedLoadsGoToTheOlderAssignment() {
        List<RepLoad> reps = List.of(
                rep(A, "1.00", 0, 0, NOW.minus(Duration.ofMinutes(5)), Set.of(), true),
                rep(B, "1.00", 0, 0, NOW.minus(Duration.ofHours(2)), Set.of(), true));
        assertThat(pick(reps, Set.of(), null, null)).isEqualTo(B);
    }

    @Test
    void repOutOfShiftIsNeverPicked() {
        // Case 4 on the policy side: the sticky owner on BREAK is simply not in the eligible list
        List<RepLoad> reps = List.of(rep(A, 10), rep(D, "1.00", 0, 0, null, Set.of(), false));
        assertThat(pick(reps, Set.of(), null, null)).isEqualTo(A);
    }

    @Test
    void case6_languageRequirementPicksTheSpeaker() {
        List<RepLoad> reps = List.of(
                rep(A, "1.00", 0, 0, null, Set.of(), true),
                rep(C, "0.50", 5, 0, null, Set.of("LANGUAGE:ta"), true));
        assertThat(pick(reps, Set.of(), "ta", null)).isEqualTo(C);
    }

    @Test
    void case7_skillsRelaxWhenTheSpeakerIsFull() {
        // C speaks Tamil but is full (15/15). Nobody else has the skill, so the lowest load among the rest wins.
        List<RepLoad> reps = List.of(
                rep(A, "1.00", 3, 0, null, Set.of(), true),
                rep(B, "1.00", 1, 0, null, Set.of(), true),
                rep(C, "0.50", 15, 0, null, Set.of("LANGUAGE:ta"), true));
        assertThat(pick(reps, Set.of(), "ta", null)).isEqualTo(B);
    }

    @Test
    void case8_noEligibleRepMeansQueue() {
        List<RepLoad> reps = List.of(rep(A, "1.00", 0, 0, null, Set.of(), false), rep(B, "1.00", 0, 0, null, Set.of(), false));
        Optional<RepLoad> chosen = RoutingPolicy.choose(reps, Set.of(), null, null);
        assertThat(chosen).isEmpty();
    }

    @Test
    void case9_hourlyCapExcludesRepEvenWithTheLowestLoad() {
        List<RepLoad> reps = List.of(
                rep(B, "1.00", 0, 8, null, Set.of(), true),   // 8 new in the last hour, cap 8
                rep(A, "1.00", 5, 0, null, Set.of(), true),
                rep(D, "1.00", 5, 0, null, Set.of(), true));
        assertThat(pick(reps, Set.of(), null, null)).isEqualTo(A);
    }

    @Test
    void excludedRepIsNotPicked() {
        List<RepLoad> reps = List.of(rep(A, 0), rep(B, 3));
        assertThat(pick(reps, Set.of(A), null, null)).isEqualTo(B);
    }

    @Test
    void noSkillRequirementMeansNoRelaxation() {
        List<RepLoad> reps = List.of(rep(A, 0));
        assertThat(RoutingPolicy.choose(reps, Set.of(), null, null)).isPresent();
    }
}
