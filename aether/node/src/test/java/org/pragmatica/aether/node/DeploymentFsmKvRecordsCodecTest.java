// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnresponsiveEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorized;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// NT-96 (deployment state machine spec R-1.5.1): a round-trip differs, or a pin is missing, for any new type.
///
/// The five keys, five values, `Generation` and `ProcessIncarnation` cross consensus, so each needs a pinned system
/// tag (an unpinned one falls into the hashed user range and `NodeCodecs` refuses to build); the four types their
/// components need (`SliceGoal`, `UnresponsiveEntry`, `DepartureState`, `DepartureCause`) are pinned with them.
/// Every value below sets each component to a value no other component shares, so a codec that swaps two fields
/// round-trips to a different record.
class DeploymentFsmKvRecordsCodecTest {
    private static final String KEY = "org.pragmatica.aether.slice.kvstore.AetherKey.";
    private static final String VALUE = "org.pragmatica.aether.slice.kvstore.AetherValue.";

    /// The pinned type names and the tags they were assigned, in assignment order.
    private static final Map<String, Integer> PINS = pins();

    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId OTHER_NODE = NodeId.nodeId("worker-9").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders-slice:1.2.3").unwrap();
    private static final BlueprintId BLUEPRINT = BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap();
    private static final Generation GENERATION = new Generation(41L, 7L);
    private static final Generation OTHER_GENERATION = new Generation(43L, 2L);
    private static final ProcessIncarnation PROCESS = new ProcessIncarnation(1_760_000_000_123L, 0x5EEDFACE0BADL);

    private static Map<String, Integer> pins() {
        var pins = new LinkedHashMap<String, Integer>();

        pins.put(KEY + "SliceDesiredKey", 2143);
        pins.put(KEY + "SliceObservedKey", 2144);
        pins.put(KEY + "DeploymentApplyKey", 2145);
        pins.put(KEY + "ArtifactJudgmentKey", 2146);
        pins.put(KEY + "NodeDepartureKey", 2147);
        pins.put(VALUE + "SliceDesiredValue", 2148);
        pins.put(VALUE + "SliceObservedValue", 2149);
        pins.put(VALUE + "DeploymentApplyValue", 2150);
        pins.put(VALUE + "ArtifactJudgmentValue", 2151);
        pins.put(VALUE + "NodeDepartureValue", 2152);
        pins.put(VALUE + "Generation", 2153);
        pins.put(VALUE + "ProcessIncarnation", 2154);
        pins.put(VALUE + "SliceGoal", 2155);
        pins.put(VALUE + "UnresponsiveEntry", 2156);
        pins.put(VALUE + "DepartureState", 2157);
        pins.put(VALUE + "DepartureCause", 2158);
        pins.put(VALUE + "SliceObservedState", 2159);
        // #3828: the directive receipt's value (wire-tag-ranges.txt 3120..3123 k3828; the key's 3120 is pinned in SystemTags beside it)
        pins.put(VALUE + "DirectiveReceiptValue", 3121);
        // #2834: the committed open set of the cluster FSM's leader-local warnings (wire-tag-ranges.txt 2902..2903 fix2834)
        pins.put(KEY + "FsmWarningKey", 2902);
        pins.put(VALUE + "FsmWarningValue", 2903);

        return Map.copyOf(pins);
    }

    @Nested
    class Pins {
        @Test
        void everyNewType_hasItsAssignedSystemTag() {
            PINS.forEach((name, tag) -> assertThat(SystemTags.tagFor(name)).as(name).isEqualTo(tag));
        }

        @Test
        void everyNewType_isRegisteredInTheNodeCodecUnderItsPin() {
            var registered = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()).registeredTypes();
            var tagsByName = new HashMap<String, Integer>();

            registered.forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

            PINS.forEach((name, tag) -> assertThat(tagsByName.get(name)).as(name).isEqualTo(tag));
        }

        /// The sealed hierarchies are the authority on what a key or value variant is, so a variant added later
        /// without a pin fails here by name instead of at the first node that boots.
        @Test
        void everyAetherKeyVariant_isPinned() {
            assertThat(unpinned(AetherKey.class)).isEmpty();
        }

        @Test
        void everyAetherValueVariant_isPinned() {
            assertThat(unpinned(AetherValue.class)).isEmpty();
        }

        private List<String> unpinned(Class<?> sealedRoot) {
            var missing = new ArrayList<String>();

            collectUnpinned(sealedRoot, missing);

            return missing;
        }

        private void collectUnpinned(Class<?> type, List<String> missing) {
            if (type.isInterface() && type.isSealed() && type.getPermittedSubclasses() != null) {
                for (var permitted : type.getPermittedSubclasses()) {
                    collectUnpinned(permitted, missing);
                }
            }

            if (!type.isInterface() && SystemTags.tagFor(type.getCanonicalName()) == SystemTags.NOT_PINNED) {
                missing.add(type.getCanonicalName());
            }
        }
    }

    @Nested
    class RoundTrips {
        @Test
        void sliceDesired_roundTripsEveryGoal() {
            for (var goal : SliceGoal.values()) {
                roundTrip(SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT),
                          new SliceDesiredValue(goal, GENERATION, 1_760_000_111_000L));
            }
        }

        @Test
        void sliceObserved_roundTripsEveryComponentDistinctly() {
            var value = new SliceObservedValue(SliceObservedState.FAILED,
                                               12L,
                                               GENERATION,
                                               PROCESS,
                                               Option.some("load failed"),
                                               true,
                                               5,
                                               List.of("handle", "describe"),
                                               1_760_000_222_000L);

            assertThat(value.methods()).as("the constructor keeps what it is given").containsExactly("handle", "describe");
            roundTrip(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT), value);
        }

        @Test
        void sliceObserved_roundTripsEveryObservedState() {
            for (var state : SliceObservedState.values()) {
                roundTrip(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT),
                          new SliceObservedValue(state, 3L, GENERATION, PROCESS, Option.none(), false, 1, List.of(), 5L));
            }
        }

        @Test
        void sliceObserved_roundTripsAbsentFailureReasonAndNoMethods() {
            roundTrip(SliceObservedKey.sliceObservedKey(OTHER_NODE, ARTIFACT),
                      new SliceObservedValue(SliceObservedState.ACTIVE,
                                             1L,
                                             OTHER_GENERATION,
                                             new ProcessIncarnation(0L, 0L),
                                             Option.none(),
                                             false,
                                             0,
                                             List.of(),
                                             0L));
        }

        /// #4534: the abort mark is part of the encoded shape, so a rebuilt leader still ends the attempt.
        @Test
        void deploymentApply_roundTripsWithAndWithoutPreviousAndAbortMark() {
            var key = DeploymentApplyKey.deploymentApplyKey(BLUEPRINT);
            var previous = AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(BLUEPRINT, List.of()), 1L);
            var orders = Artifact.artifact("org.example:orders:1.2.2").unwrap();
            var billing = Artifact.artifact("org.example:billing:1.2.3").unwrap();
            var targetsBefore = Map.of(orders.base(),
                                       Option.some(SliceTargetValue.sliceTargetValue(orders.version(), 3, BLUEPRINT)),
                                       billing.base(),
                                       Option.<SliceTargetValue>none());

            roundTrip(key, DeploymentApplyValue.deploymentApplyValue(BLUEPRINT, "attempt-17", Option.some(previous), 1_760_000_333_000L, targetsBefore));

            var open = DeploymentApplyValue.deploymentApplyValue(BLUEPRINT, "attempt-18", Option.none(), 1_760_000_444_000L, Map.of());

            assertThat(open.abortRequested()).as("a published apply is not marked").isFalse();
            assertThat(open.withAbortRequested().abortRequested()).isTrue();
            roundTrip(key, open);
            roundTrip(key, open.withAbortRequested());
        }

        @Test
        void artifactJudgment_roundTripsUnresponsiveMap() {
            var key = ArtifactJudgmentKey.artifactJudgmentKey(ARTIFACT);
            var unresponsive = Map.of(NODE,
                                      new UnresponsiveEntry(GENERATION, SliceGoal.ACTIVE, 1_760_000_555_000L),
                                      OTHER_NODE,
                                      new UnresponsiveEntry(OTHER_GENERATION, SliceGoal.LOADED, 1_760_000_666_000L));

            var judgment = new ArtifactJudgmentValue(true, Map.of(NODE, 4, OTHER_NODE, 2), unresponsive, Set.of());

            assertThat(judgment.unresponsive()).as("the constructor keeps what it is given").isEqualTo(unresponsive);
            roundTrip(key, judgment);
            roundTrip(key, new ArtifactJudgmentValue(false, Map.of(), Map.of(), Set.of()));
        }

        /// CF-8 (#2759): the judged attempts are part of the encoded shape, so a rebuilt leader scopes the ALL_OR_NOTHING
        /// rollback to the attempts the mark judged; they are held sorted, so the re-encoded bytes are identical.
        @Test
        void artifactJudgment_roundTripsJudgedAttempts() {
            var key = ArtifactJudgmentKey.artifactJudgmentKey(ARTIFACT);

            var judgment = new ArtifactJudgmentValue(true, Map.of(), Map.of(), Set.of("attempt-2", "attempt-1", "attempt-3"));

            assertThat(judgment.judgedAttempts()).as("held sorted: every node encodes the same bytes")
                                                 .containsExactly("attempt-1", "attempt-2", "attempt-3");
            roundTrip(key, judgment);
        }

        @Test
        void nodeDeparture_roundTripsEveryStateAndCause() {
            var key = NodeDepartureKey.nodeDepartureKey(NODE);

            for (var cause : DepartureCause.values()) {
                roundTrip(key, new NodeDepartureValue(DepartureState.DEPARTED, 6L, PROCESS, Option.some(cause), 1_760_000_777_000L));
            }
            roundTrip(key, new NodeDepartureValue(DepartureState.ADMITTED, 7L, PROCESS, Option.none(), 1_760_000_888_000L));
        }

        @Test
        void nodeDeparture_roundTripsUnknownEpochAndProcess() {
            roundTrip(NodeDepartureKey.nodeDepartureKey(OTHER_NODE),
                      new NodeDepartureValue(DepartureState.DEPARTED,
                                             0L,
                                             new ProcessIncarnation(0L, 0L),
                                             Option.some(DepartureCause.STALE),
                                             1L));
        }

        /// #3828: the receipt carries the role of the directive it was issued with, and is a leader-authorized write.
        @Test
        void directiveReceipt_roundTripsTheRole() {
            var key = DirectiveReceiptKey.directiveReceiptKey(NODE);

            roundTrip(key, DirectiveReceiptValue.directiveReceiptValue("core"));
            roundTrip(key, DirectiveReceiptValue.directiveReceiptValue("worker"));
            roundTrip(key, DirectiveReceiptValue.directiveReceiptValue("r\u00f4le-\u2603"));
            assertThat(DirectiveReceiptValue.directiveReceiptValue("core")).isInstanceOf(LeaderAuthorized.class);
        }

        @Test
        void directiveReceipt_differentRolesAreDifferentValues() {
            assertThat(DirectiveReceiptValue.directiveReceiptValue("core"))
                .isNotEqualTo(DirectiveReceiptValue.directiveReceiptValue("worker"));
        }

        private static FsmWarningValue row(Map<String, String> members, boolean open, String message, long revision) {
            return FsmWarningValue.fsmWarningValue(members, open, message, revision, OTHER_NODE, PROCESS, 3L);
        }

        /// #2834: an open warning with no members (a single-instance subject) and one whose members are the held nodes with their hold
        /// signature. The members are held sorted, so two nodes holding the same open set encode the same bytes.
        @Test
        void fsmWarning_roundTripsWithAndWithoutMembers() {
            roundTrip(FsmWarningKey.fsmWarningKey("invalid-placement", ARTIFACT.asString()), row(Map.of(), true, "opened", 0L));

            var members = new LinkedHashMap<String, String>();

            members.put(OTHER_NODE.id(), "v2:orders");
            members.put(NODE.id(), "v1:orders");
            var held = row(members, true, "held", 0L);

            assertThat(held.members().keySet()).as("held sorted by node id").containsExactly(NODE.id(), OTHER_NODE.id());
            roundTrip(FsmWarningKey.fsmWarningKey("schema-hold", ARTIFACT.asString()), held);
        }

        /// #3274: the `open` and `message` components survive the codec, an open and a closed row. Red when a decoder drops or swaps either.
        @Test
        void fsmWarning_roundTripsAnOpenAndAClosedRow() {
            roundTrip(FsmWarningKey.fsmWarningKey("retry-exhausted-unsettled", ARTIFACT.asString()), row(Map.of(), false, "closed", 0L));
            roundTrip(FsmWarningKey.fsmWarningKey("schema-hold", ARTIFACT.asString()), row(Map.of(NODE.id(), "v1:orders"), true, "held", 0L));
        }

        /// #3274: the `revision` component survives the codec. Red when a decoder drops it: every other round trip here carries revision 0.
        @Test
        void fsmWarning_roundTripsANonZeroRevision() {
            roundTrip(FsmWarningKey.fsmWarningKey("invalid-placement", ARTIFACT.asString()), row(Map.of(NODE.id(), "v1:orders"), false, "closed", 7L));
        }

        /// #3274: the writer stamp (`writerNode`, `writerProcess`, `writerIncarnation`) survives the codec. Red when a decoder drops or swaps a
        /// component: rule O tells a node's own rows from an earlier self's and from another node's by it.
        @Test
        void fsmWarning_roundTripsTheWriterStamp() {
            var decoded = FsmWarningValue.fsmWarningValue(Map.of(), true, "opened", 2L, NODE, new ProcessIncarnation(5L, 6L), 9L);

            roundTrip(FsmWarningKey.fsmWarningKey("invalid-placement", ARTIFACT.asString()), decoded);
        }

        /// Writes the command, reads it back, then writes the decoded command again: the value must come back equal
        /// AND the second encoding must be the same bytes as the first, so a decoder that loses or reorders a
        /// component cannot hide behind a lenient `equals`.
        private void roundTrip(AetherKey key, AetherValue value) {
            var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
            var first = Unpooled.buffer();

            codec.write(first, new KVCommand.Put<AetherKey, AetherValue>(key, value));
            var encoded = ByteBufUtil.getBytes(first);
            KVCommand.Put<?, ?> decoded = codec.read(first);
            var second = Unpooled.buffer();

            codec.write(second, decoded);

            assertThat(decoded.key()).isEqualTo(key);
            assertThat(decoded.value()).isEqualTo(value);
            assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
            assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
        }
    }

    @Nested
    class Generations {
        @Test
        void compareTo_ordersLexicographically_viewSequenceBeforeCounter() {
            assertThat(new Generation(1L, 99L)).isLessThan(new Generation(2L, 0L));
            assertThat(new Generation(2L, 3L)).isLessThan(new Generation(2L, 4L));
            assertThat(new Generation(2L, 3L)).isEqualByComparingTo(new Generation(2L, 3L));
            assertThat(new Generation(3L, 0L)).isGreaterThan(new Generation(2L, Long.MAX_VALUE));
        }
    }

    @Nested
    class KeyStrings {
        @Test
        void keys_roundTripThroughTheirCanonicalString() {
            var desired = SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT);
            var observed = SliceObservedKey.sliceObservedKey(NODE, ARTIFACT);
            var apply = DeploymentApplyKey.deploymentApplyKey(BLUEPRINT);
            var judgment = ArtifactJudgmentKey.artifactJudgmentKey(ARTIFACT);
            var departure = NodeDepartureKey.nodeDepartureKey(NODE);

            assertThat(SliceDesiredKey.sliceDesiredKey(desired.asString()).unwrap()).isEqualTo(desired);
            assertThat(SliceObservedKey.sliceObservedKey(observed.asString()).unwrap()).isEqualTo(observed);
            assertThat(DeploymentApplyKey.deploymentApplyKey(apply.asString()).unwrap()).isEqualTo(apply);
            assertThat(ArtifactJudgmentKey.artifactJudgmentKey(judgment.asString()).unwrap()).isEqualTo(judgment);
            assertThat(NodeDepartureKey.nodeDepartureKey(departure.asString()).unwrap()).isEqualTo(departure);
        }

        @Test
        void desiredAndObservedKeys_neverShareAString() {
            assertThat(SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT).asString())
                .isNotEqualTo(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT).asString());
            assertThat(SliceDesiredKey.sliceDesiredKey(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT).asString()).isFailure())
                .isTrue();
            assertThat(SliceObservedKey.sliceObservedKey(SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT).asString()).isFailure())
                .isTrue();
        }

        @Test
        void malformedStrings_areRefused() {
            assertThat(SliceDesiredKey.sliceDesiredKey("slice-desired/core-7").isFailure()).isTrue();
            assertThat(SliceDesiredKey.sliceDesiredKey("slice-desired//org.example:orders-slice:1.2.3").isFailure()).isTrue();
            assertThat(SliceObservedKey.sliceObservedKey("slice-observed/core-7/").isFailure()).isTrue();
            assertThat(DeploymentApplyKey.deploymentApplyKey("deployment-apply/").isFailure()).isTrue();
            assertThat(ArtifactJudgmentKey.artifactJudgmentKey("artifact-judgment/").isFailure()).isTrue();
            assertThat(NodeDepartureKey.nodeDepartureKey("node-departure/").isFailure()).isTrue();
        }

        @Test
        void everyKey_usesItsLiteralPrefix() {
            assertThat(SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT).asString()).startsWith("slice-desired/");
            assertThat(SliceObservedKey.sliceObservedKey(NODE, ARTIFACT).asString()).startsWith("slice-observed/");
            assertThat(DeploymentApplyKey.deploymentApplyKey(BLUEPRINT).asString()).startsWith("deployment-apply/");
            assertThat(ArtifactJudgmentKey.artifactJudgmentKey(ARTIFACT).asString()).startsWith("artifact-judgment/");
            assertThat(NodeDepartureKey.nodeDepartureKey(NODE).asString()).startsWith("node-departure/");
        }

        /// Each parser refuses a string that is not its own: junk, a sibling prefix, a live key's string (the
        /// legacy `node-artifact/` namespace the new keys must never alias) and every other new key's string.
        @Test
        void everyParser_refusesAForeignString() {
            var strings = List.of(SliceDesiredKey.sliceDesiredKey(NODE, ARTIFACT).asString(),
                                  SliceObservedKey.sliceObservedKey(NODE, ARTIFACT).asString(),
                                  DeploymentApplyKey.deploymentApplyKey(BLUEPRINT).asString(),
                                  ArtifactJudgmentKey.artifactJudgmentKey(ARTIFACT).asString(),
                                  NodeDepartureKey.nodeDepartureKey(NODE).asString());
            var foreign = new ArrayList<>(strings);

            foreign.addAll(List.of("foo",
                                   "",
                                   "slice-desired",
                                   "node-artifact/core-7/org.example:orders-slice:1.2.3",
                                   "node-routes/core-7/org.example:orders-slice:1.2.3",
                                   "node-artifact/core-7"));

            var parsers = List.<Function<String, Result<?>>>of(SliceDesiredKey::sliceDesiredKey,
                                                              SliceObservedKey::sliceObservedKey,
                                                              DeploymentApplyKey::deploymentApplyKey,
                                                              ArtifactJudgmentKey::artifactJudgmentKey,
                                                              NodeDepartureKey::nodeDepartureKey);

            for (var i = 0; i < parsers.size(); i++) {
                for (var text : foreign) {
                    if (!text.equals(strings.get(i))) {
                        assertThat(parsers.get(i).apply(text).isFailure()).as("parser %d accepted '%s'", i, text).isTrue();
                    }
                }
                assertThat(parsers.get(i).apply(strings.get(i)).isSuccess()).as("parser %d own string", i).isTrue();
            }
        }
    }

    @Nested
    class DefensiveCopies {
        @Test
        void sliceObserved_doesNotSeeLaterChangesToTheMethodsList() {
            var source = new ArrayList<>(List.of("handle"));
            var value = new SliceObservedValue(SliceObservedState.ACTIVE, 1L, GENERATION, PROCESS, Option.none(), false, 1, source, 1L);

            source.add("injected");

            assertThat(value.methods()).containsExactly("handle");
        }

        @Test
        void artifactJudgment_doesNotSeeLaterChangesToTheUnresponsiveMap() {
            var source = new HashMap<NodeId, UnresponsiveEntry>();

            source.put(NODE, new UnresponsiveEntry(GENERATION, SliceGoal.ACTIVE, 1L));

            var value = new ArtifactJudgmentValue(false, Map.of(), source, Set.of());

            source.put(OTHER_NODE, new UnresponsiveEntry(OTHER_GENERATION, SliceGoal.LOADED, 2L));

            assertThat(value.unresponsive()).containsOnlyKeys(NODE);
        }
    }

    @Nested
    class ObservedStates {
        @Test
        void sliceObservedState_keepsTheSpecOrder_unknownLast() {
            assertThat(SliceObservedState.values()).extracting(Enum::name)
                                                   .containsExactly("LOADING",
                                                                    "LOADED",
                                                                    "ACTIVATING",
                                                                    "ACTIVE",
                                                                    "DEACTIVATING",
                                                                    "FAILED",
                                                                    "UNLOADING",
                                                                    "UNLOADED",
                                                                    "UNKNOWN");
        }
    }
}
