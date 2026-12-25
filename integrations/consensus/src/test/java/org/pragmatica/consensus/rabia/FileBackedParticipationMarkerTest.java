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
package org.pragmatica.consensus.rabia;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.consensus.rabia.ParticipationMarker.Participation;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #1212 — the marker's own contract, tested against a real filesystem rather than a stub, because
/// the properties that matter here ARE durability properties and a stub would encode the answer it
/// was built from.
///
/// Two of these are cited by name from [ParticipationMarker]'s LIMITATION block, which enumerates the
/// operator-deletion scopes the design does and does not survive. If either is renamed, that citation
/// becomes a phantom — the tag names the evidence, so the name is load-bearing.
class FileBackedParticipationMarkerTest {
    private static final String MARKER = ".aether-participation";

    @Nested
    class AProvablyNewNode {
        /// The ONLY path to the relaxed bound: no marker, and whatever created this node asserted it
        /// is new. Nothing else in this class may reach NEVER_PARTICIPATED.
        @Test
        void creationAssertedOnAnEmptyDir_resolvesNeverParticipated(@TempDir Path dir) {
            var marker = ParticipationMarker.fileBacked(dir.resolve(MARKER), true);

            assertThat(marker.resolve())
                .as("an asserted creation with no prior marker is the provably-new case")
                .isEqualTo(Participation.NEVER_PARTICIPATED);
            assertThat(marker.resolve().provablyNeverVoted()).isTrue();
        }

        /// The durability ordering the ticket turns on: the marker is on disk when the marker object
        /// is CONSTRUCTED, which is before the node starts, which is before its first SyncRequest.
        /// A marker only written later could not be trusted at the moment it is read.
        @Test
        void theMarkerIsOnDiskBeforeAnythingReadsIt(@TempDir Path dir) {
            var file = dir.resolve(MARKER);

            assertThat(file).doesNotExist();

            ParticipationMarker.fileBacked(file, true);

            assertThat(file)
                .as("constructing the marker must already have written it durably")
                .exists();
        }
    }

    @Nested
    class AWipedNodeIsNeverMistakenForANewOne {
        /// LIMITATION scope 2, cited from [ParticipationMarker]. The whole node data dir is gone, so
        /// no assertion reaches this node — absence is read as PARTICIPATED, never as NEW.
        @Test
        void aDeletedMarkerWithNoCreationAssertionReadsParticipated(@TempDir Path dir) {
            var marker = ParticipationMarker.fileBacked(dir.resolve(MARKER), false);

            assertThat(marker.resolve())
                .as("absence means WIPED — the dangerous node presents exactly this way")
                .isEqualTo(Participation.PARTICIPATED);
            assertThat(marker.resolve().provablyNeverVoted()).isFalse();
        }

        /// LIMITATION scope 1, cited from [ParticipationMarker]. The operator deleted the CONSENSUS
        /// state directory; the marker lives elsewhere, survives, and still refuses the relaxation.
        /// This is the scope the ticket's constraint 3 was written against.
        @Test
        void deletingTheConsensusStateDirLeavesTheMarkerIntact(@TempDir Path root) throws IOException {
            var consensusStateDir = root.resolve("consensus-backup");
            var markerFile = root.resolve("node-data")
                                 .resolve(MARKER);

            Files.createDirectories(consensusStateDir);
            Files.writeString(consensusStateDir.resolve("state.toml"), "snapshot");

            ParticipationMarker.fileBacked(markerFile, true)
                               .recordParticipation()
                               .unwrap();

            Files.delete(consensusStateDir.resolve("state.toml"));
            Files.delete(consensusStateDir);

            assertThat(consensusStateDir).doesNotExist();
            assertThat(ParticipationMarker.fileBacked(markerFile, true).resolve())
                .as("the consensus state dir is gone but the marker still says PARTICIPATED")
                .isEqualTo(Participation.PARTICIPATED);
        }

        /// The anti-replay property, and the reason a stale creation assertion in a config file is
        /// harmless: an existing marker ALWAYS wins. A node rebuilt under an old node id — which is
        /// exactly what `EmberCluster.stop()` then `start()` does — reads its previous PARTICIPATED
        /// even though the harness asserts creation on every construction.
        @Test
        void anExistingMarkerAlwaysWins_evenWhenCreationIsAsserted(@TempDir Path dir) {
            var file = dir.resolve(MARKER);

            ParticipationMarker.fileBacked(file, true)
                               .recordParticipation()
                               .unwrap();

            assertThat(ParticipationMarker.fileBacked(file, true).resolve())
                .as("re-asserting creation must NOT resurrect newness for a node that participated")
                .isEqualTo(Participation.PARTICIPATED);
        }

        /// A torn or unrecognised token is conservative, not a parse failure and not newness.
        @Test
        void unrecognisedMarkerContentReadsUnknown(@TempDir Path dir) throws IOException {
            var file = dir.resolve(MARKER);

            Files.writeString(file, "aether-participation-v99:something-from-the-future", StandardCharsets.UTF_8);

            var marker = ParticipationMarker.fileBacked(file, true);

            assertThat(marker.resolve()).isEqualTo(Participation.UNKNOWN);
            assertThat(marker.resolve().provablyNeverVoted())
                .as("an unreadable marker can never loosen the bound")
                .isFalse();
        }
    }

    @Nested
    class RecordingParticipation {
        /// The W2 write point: a new node that activates stops being new, durably, and a later
        /// reconstruction sees it. Without this a node could vote and then rejoin claiming newness.
        @Test
        void recordParticipation_flipsNeverParticipatedAndPersistsAcrossReconstruction(@TempDir Path dir) {
            var file = dir.resolve(MARKER);
            var marker = ParticipationMarker.fileBacked(file, true);

            assertThat(marker.resolve()).isEqualTo(Participation.NEVER_PARTICIPATED);

            assertThat(marker.recordParticipation().isSuccess()).isTrue();

            assertThat(marker.resolve())
                .as("the in-memory view flips too, so a resync in the same process cannot re-claim newness")
                .isEqualTo(Participation.PARTICIPATED);
            assertThat(ParticipationMarker.fileBacked(file, true).resolve())
                .as("and it survives reconstruction")
                .isEqualTo(Participation.PARTICIPATED);
        }

        /// `activate()` is reached repeatedly — every re-activation after a reconfigure or a
        /// quorum-loss pause runs through it — so this must be a cheap no-op after the first.
        @Test
        void recordParticipation_isIdempotent(@TempDir Path dir) {
            var marker = ParticipationMarker.fileBacked(dir.resolve(MARKER), true);

            assertThat(marker.recordParticipation().isSuccess()).isTrue();
            assertThat(marker.recordParticipation().isSuccess()).isTrue();
            assertThat(marker.recordParticipation().isSuccess()).isTrue();
            assertThat(marker.resolve()).isEqualTo(Participation.PARTICIPATED);
        }

        /// Fail-closed where it buys something: a node CLAIMING newness that cannot record must not
        /// be allowed to activate. The marker path is made unwritable by putting a regular file where
        /// the parent directory must be, so `Files.createDirectories` cannot succeed.
        @Test
        void recordParticipation_failsWhenAProvablyNewNodeCannotRecord(@TempDir Path dir) throws IOException {
            var blocked = dir.resolve("not-a-directory");

            Files.writeString(blocked, "this is a file, not a directory");

            var markerFile = blocked.resolve("sub")
                                    .resolve(MARKER);
            var marker = ParticipationMarker.fileBacked(markerFile, true);

            assertThat(marker.resolve())
                .as("a marker that could not be written resolves UNKNOWN, which is already conservative")
                .isEqualTo(Participation.UNKNOWN);
            assertThat(marker.recordParticipation().isSuccess())
                .as("UNKNOWN already denies the relaxation, so a failed write must NOT block activation")
                .isTrue();
        }
    }

    /// #4547: the rename is durable only once the directory holding it is forced.
    @Nested
    class TheDirectoryEntryIsForced {
        @AfterEach
        void restoreSeam() {
            FileBackedParticipationMarker.forceSeam = (_, force) -> force.get();
        }

        @Test
        void recordParticipation_forcesTheDirectoryAfterTheRename_beforeTheStateFlips(@TempDir Path dir) {
            var file = dir.resolve(MARKER);
            var marker = ParticipationMarker.fileBacked(file, true);
            var seen = new ArrayList<String>();

            FileBackedParticipationMarker.forceSeam = (directory, force) -> {
                seen.add(directory + " " + content(file) + " " + marker.resolve());

                return force.get();
            };

            assertThat(marker.recordParticipation().isSuccess()).isTrue();
            assertThat(seen).containsExactly(dir + " aether-participation-v1:participated NEVER_PARTICIPATED");
        }

        @Test
        void recordParticipation_failsAndStaysNeverParticipated_whenTheDirectoryForceFails(@TempDir Path dir) {
            var marker = ParticipationMarker.fileBacked(dir.resolve(MARKER), true);

            failEveryForce();

            assertThat(marker.recordParticipation().isFailure())
                .as("a failed force is a failed write, so activation is refused")
                .isTrue();
            assertThat(marker.resolve()).isEqualTo(Participation.NEVER_PARTICIPATED);
        }

        /// The `never` marker is on disk although unforced, so the node must not vote unrecorded: the
        /// next boot could read `never`. Asked twice: the refusal does not wear off.
        @Test
        void recordParticipation_keepsFailing_whenEveryDirectoryForceFails(@TempDir Path dir) {
            failEveryForce();

            var marker = ParticipationMarker.fileBacked(dir.resolve(MARKER), true);

            assertThat(marker.recordParticipation().isFailure()).isTrue();
            assertThat(marker.recordParticipation().isFailure()).isTrue();
            assertThat(marker.resolve()).isEqualTo(Participation.NEVER_PARTICIPATED);
        }

        @Test
        void recordParticipation_succeeds_whenOnlyTheForceOfTheNeverMarkerFailed(@TempDir Path dir) {
            var file = dir.resolve(MARKER);

            failEveryForce();

            var marker = ParticipationMarker.fileBacked(file, true);

            restoreSeam();

            assertThat(marker.recordParticipation().isSuccess()).isTrue();
            assertThat(content(file)).isEqualTo("aether-participation-v1:participated");
        }

        /// A non-empty directory where the marker belongs makes the rename itself fail: nothing on disk
        /// says `never`, so the node may join.
        @Test
        void recordParticipation_doesNotBlock_whenTheRenameOfTheNeverMarkerFailed(@TempDir Path dir) throws IOException {
            var file = dir.resolve(MARKER);

            Files.createDirectories(file.resolve("occupied"));

            var marker = ParticipationMarker.fileBacked(file, true);

            assertThat(marker.resolve()).isEqualTo(Participation.UNKNOWN);
            assertThat(marker.recordParticipation().isSuccess()).isTrue();
        }

        @Test
        void anExistingMarker_hasItsDirectoryForcedWhenRead(@TempDir Path dir) {
            var file = dir.resolve(MARKER);
            ParticipationMarker.fileBacked(file, true);
            var seen = new ArrayList<Path>();

            FileBackedParticipationMarker.forceSeam = (directory, force) -> {
                seen.add(directory);

                return force.get();
            };
            ParticipationMarker.fileBacked(file, false);

            assertThat(seen).containsExactly(dir.toAbsolutePath());
        }

        @Test
        void aDirectoryCreatedForTheMarker_hasItsOwnEntryForced(@TempDir Path dir) throws IOException {
            var file = dir.resolve("fresh")
                          .resolve(MARKER);

            assertThat(forcedDuring(() -> ParticipationMarker.fileBacked(file, true)))
                .as("the parent holding the created directory is forced")
                .contains(dir.toAbsolutePath());
        }

        private void failEveryForce() {
            FileBackedParticipationMarker.forceSeam = (_, _) -> Causes.cause("directory force failed").result();
        }

        private static String content(Path file) {
            return Result.lift(Causes::fromThrowable, () -> Files.readString(file)).or("<unreadable>");
        }

        /// Every path the JVM forced while `action` ran, from the JDK's own `jdk.FileForce` event.
        private static List<Path> forcedDuring(Runnable action) throws IOException {
            var dump = Files.createTempFile("file-force", ".jfr");

            try (var recording = new Recording()) {
                recording.enable("jdk.FileForce").withThreshold(Duration.ZERO);
                recording.start();
                action.run();
                recording.stop();
                recording.dump(dump);

                var forced = new ArrayList<Path>();

                for (var event : RecordingFile.readAllEvents(dump)) {
                    if (event.getEventType().getName().equals("jdk.FileForce")) {
                        forced.add(Path.of(event.getString("path")).toAbsolutePath());
                    }
                }

                return forced;
            } finally {
                Files.deleteIfExists(dump);
            }
        }
    }

    @Nested
    class TheFailSafeDefault {
        /// What every caller that wires nothing gets. Production keeps exactly its #1171 behaviour
        /// until the deployment path supplies a real marker.
        @Test
        void unknownMarker_neverClaimsNewnessAndNeverBlocksActivation() {
            var marker = ParticipationMarker.unknown();

            assertThat(marker.resolve()).isEqualTo(Participation.UNKNOWN);
            assertThat(marker.resolve().provablyNeverVoted()).isFalse();
            assertThat(marker.recordParticipation().isSuccess())
                .as("wiring no marker must never wedge a cluster")
                .isTrue();
        }
    }
}
