/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.serialization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// Pins the range ledger `wire-tag-ranges.txt` (#2822) against [SystemTags]: reserve first, then allocate
/// inside the range. The ledger says who MAY take a number; [SystemTags] stays the authority for which type
/// HAS it. Two parallel lanes picking the same free number is the collision this exists to prevent, and
/// without a reservation it is found only by hand-checking every open PR.
class SystemTagsLedgerTest {
    private static final String LEDGER = "wire-tag-ranges.txt";
    /// Tombstoned stream-mem tags (C-STR-1 Q15): never allocated, so no class may be pinned to any of them. Wave 2 adds 3010, 3014, 3017.
    private static final Set<Integer> RETIRED_STREAM_TAGS = Set.of(3011, 3012, 3013, 3015, 3016);
    private static final String ARTIFACT_CONTENT_VALUE = "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue";
    /// The Rabia Wave 1 RG wire records (C-RAB-SEQ-1.am1).
    private static final List<String> RABIA_W1_RECORDS = List.of("org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat",
                                                                 "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq",
                                                                 "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp",
                                                                 "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq",
                                                                 "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp");

    /// One ledger line: `<from>..<to> <owner> <date> <note>`.
    record Reservation(int from, int to, String owner, LocalDate date, String note, int line) {
        static Reservation parse(int line, String text) {
            var fields = text.trim()
                             .split("\\s+", 4);

            assertTrue(fields.length >= 3, "%s:%d needs '<from>..<to> <owner> <date> <note>', got: %s".formatted(LEDGER, line, text));

            var bounds = fields[0].split("\\.\\.");

            assertTrue(bounds.length == 2, "%s:%d range must read <from>..<to>, got: %s".formatted(LEDGER, line, fields[0]));

            return new Reservation(Integer.parseInt(bounds[0]),
                                   Integer.parseInt(bounds[1]),
                                   fields[1],
                                   LocalDate.parse(fields[2]),
                                   fields.length > 3
                                   ? fields[3]
                                   : "",
                                   line);
        }

        boolean contains(int tag) {
            return tag >= from && tag <= to;
        }

        String describe() {
            return "%d..%d %s (%s:%d)".formatted(from, to, owner, LEDGER, line);
        }
    }

    private static List<Reservation> ledger() throws Exception {
        var path = Path.of(SystemTags.class.getResource(LEDGER)
                                           .toURI());
        var lines = Files.readAllLines(path);

        return IntStream.range(0, lines.size())
                        .filter(index -> isReservation(lines.get(index)))
                        .mapToObj(index -> Reservation.parse(index + 1,
                                                             lines.get(index)))
                        .toList();
    }

    private static boolean isReservation(String line) {
        return !line.isBlank() && !line.stripLeading()
                                       .startsWith("#");
    }

    /// A reservation outside the system range, or backwards, would reserve nothing or reserve the user
    /// range that [SliceCodec#deterministicTag] owns.
    @Test
    void everyReservation_isAWellFormedRangeInsideTheSystemRange() throws Exception {
        var reservations = ledger();

        assertFalse(reservations.isEmpty(), LEDGER + " has no reservations");
        reservations.forEach(SystemTagsLedgerTest::assertWellFormed);
    }

    private static void assertWellFormed(Reservation reservation) {
        assertTrue(reservation.from() >= 0 && reservation.from() <= reservation.to() && reservation.to() <= SliceCodec.SYSTEM_TAG_MAX,
                   "%s must satisfy 0 <= from <= to <= %d".formatted(reservation.describe(), SliceCodec.SYSTEM_TAG_MAX));
    }

    /// Two lanes holding one number is the whole failure. Sorted by start, an overlap shows as a
    /// reservation that begins at or before the end of its predecessor.
    @Test
    void noTwoReservations_overlap() throws Exception {
        var sorted = ledger().stream()
                             .sorted(Comparator.comparingInt(Reservation::from))
                             .toList();

        IntStream.range(1, sorted.size())
                 .forEach(index -> assertNoOverlap(sorted.get(index - 1),
                                                   sorted.get(index)));
    }

    private static void assertNoOverlap(Reservation earlier, Reservation later) {
        assertTrue(later.from() > earlier.to(), "Reservations overlap: %s and %s".formatted(earlier.describe(), later.describe()));
    }

    /// The rule itself: a pin with no reservation was allocated without reserving first. The fix is a ledger
    /// line committed BEFORE the pin, not a widened range for a pin that is already written.
    @Test
    void everyPinnedTag_liesInsideAReservedRange() throws Exception {
        var reservations = ledger();

        SystemTags.TAGS.forEach((name, tag) -> assertReserved(reservations, name, tag));
    }

    private static void assertReserved(List<Reservation> reservations, String name, int tag) {
        assertTrue(reservations.stream()
                               .anyMatch(reservation -> reservation.contains(tag)),
                   "%s is pinned to %d, which no reservation in %s covers: reserve a range first, then allocate inside it".formatted(name,
                                                                                                                                      tag,
                                                                                                                                      LEDGER));
    }

    /// #420 T12 (design r13; run red at rc6 in `red-rows-420.md`): the tag lies in the block assigned to #420.
    @Test
    void artifactContentValue_movedToAssignedBlock() {
        var tag = SystemTags.tagFor(ARTIFACT_CONTENT_VALUE);

        assertTrue(tag != SystemTags.NOT_PINNED, "PRECONDITION ArtifactContentValue is pinned in SystemTags.TAGS");
        assertTrue(tag >= 2990 && tag <= 2999, "ArtifactContentValue's tag must be in 2990..2999 but is " + tag);
    }

    /// #3303 RA-0: 2986..2989 is reserved for restore authority (know `d021c7b150`), and the reservation is exact.
    /// RA-2 pinned `Refusal` and `RefusalKind` at 2986..2987, which retired RA-0's no-pin tripwire half.
    @Test
    void restoreAuthority_reserves2986to2989() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("restore-authority-3303"))
                            .toList();

        assertEquals(1, owned.size(), "restore-authority-3303 must hold exactly one reservation in " + LEDGER);
        assertEquals(2986, owned.getFirst().from(), "restore-authority-3303 must start at 2986");
        assertEquals(2989, owned.getFirst().to(), "restore-authority-3303 must end at 2989");
    }

    /// #3303 stream split: 3038..3069 is reserved for the stream split and merge lanes, and the reservation is exact.
    /// The second half is a tripwire: while nothing is pinned inside the block, it fails the lane that pins the
    /// first tag, which deletes it.
    @Test
    void splitSp_reserves3038to3069() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("split-sp"))
                            .toList();

        assertEquals(1, owned.size(), "split-sp must hold exactly one reservation in " + LEDGER);
        assertEquals(3038, owned.getFirst().from(), "split-sp must start at 3038");
        assertEquals(3069, owned.getFirst().to(), "split-sp must end at 3069");

        SystemTags.TAGS.forEach(SystemTagsLedgerTest::assertNotInSplitSpRange);
    }

    private static void assertNotInSplitSpRange(String name, int tag) {
        assertFalse(tag >= 3038 && tag <= 3069,
                    "SP1a pinned in 3038..3069: delete this half (%s is pinned to %d)".formatted(name, tag));
    }

    /// #3303 S4b: 3070..3109 is reserved for the stream split state (partition state, epoch floor, life outcome), and the
    /// reservation is exact. This case asserts the range only: the first pin into the block lands in a later step.
    @Test
    void s4b_reserves3070to3109() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("s4b"))
                            .toList();

        assertEquals(1, owned.size(), "s4b must hold exactly one reservation in " + LEDGER);
        assertEquals(3070, owned.getFirst().from(), "s4b must start at 3070");
        assertEquals(3109, owned.getFirst().to(), "s4b must end at 3109");
    }

    /// #3303 A3a: 3018..3037 belongs to the arc lanes (know `f3033886ee`); A3a pins the seed-offer and arc-waiver keys at 3018 and 3019.
    /// The reservation is exact, and both pins lie inside it.
    @Test
    void arcKeys_areInsideTheArcReservation() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("arc-3303"))
                            .toList();

        assertEquals(1, owned.size(), "arc-3303 must hold exactly one reservation in " + LEDGER);
        assertEquals(3018, owned.getFirst().from(), "arc-3303 must start at 3018");
        assertEquals(3037, owned.getFirst().to(), "arc-3303 must end at 3037");
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherKey.EntitySeedOfferKey");
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherKey.EntityArcWaiverKey");
    }

    /// #3303 A3b: the arc values take the next four numbers of the same reservation, 3020..3023.
    @Test
    void arcValues_areInsideTheArcReservation() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("arc-3303"))
                            .toList();

        assertEquals(1, owned.size(), "arc-3303 must hold exactly one reservation in " + LEDGER);
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue");
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue.OfferEntry");
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue");
        assertArcPinInside(owned.getFirst(), "org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue.WaiverCase");
    }

    /// C-RAB-SEQ-1.am1: Rabia Wave 1 RG pins its wire records only inside the rabia-w1 reservation 3300..3339, and the
    /// reservation is exact. A record pinned at 3340 or beyond goes red here even once a later reservation covers that number.
    @Test
    void rabiaW1Records_areInsideTheRabiaW1Reservation() throws Exception {
        var owned = ledger().stream()
                            .filter(reservation -> reservation.owner()
                                                              .equals("rabia-w1"))
                            .toList();

        assertEquals(1, owned.size(), "rabia-w1 must hold exactly one reservation in " + LEDGER);
        assertEquals(3300, owned.getFirst().from(), "rabia-w1 must start at 3300");
        assertEquals(3339, owned.getFirst().to(), "rabia-w1 must end at 3339");
        RABIA_W1_RECORDS.forEach(name -> assertArcPinInside(owned.getFirst(), name));
    }

    private static void assertArcPinInside(Reservation reservation, String name) {
        var tag = SystemTags.tagFor(name);

        assertTrue(tag != SystemTags.NOT_PINNED, "PRECONDITION " + name + " is pinned in SystemTags.TAGS");
        assertTrue(reservation.contains(tag), name + " must lie in " + reservation.describe() + " but is " + tag);
    }

    /// C-STR-1 Q15: a tombstoned stream tag never gets a pin.
    @Test
    void retiredStreamTags_haveNoLiveClass() {
        SystemTags.TAGS.forEach(SystemTagsLedgerTest::assertNotRetired);
    }

    private static void assertNotRetired(String name, int tag) {
        assertFalse(RETIRED_STREAM_TAGS.contains(tag),
                    "tag %d is RETIRED (never allocated) but %s is pinned to it".formatted(tag, name));
    }
}
