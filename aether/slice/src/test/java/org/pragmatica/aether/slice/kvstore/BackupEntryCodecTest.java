// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityArcWaiverKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntitySeedOfferKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GossipKeyRotationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.PreviousVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue.WaiverCase;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue.OfferEntry;
import org.pragmatica.aether.slice.kvstore.AetherValue.GossipKeyRotationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PreviousVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupDocument;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupError;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupHeader;
import org.pragmatica.aether.slice.kvstore.BackupFixtures.Fixture;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.slice.kvstore.BackupFixtures.AWKWARD;
import static org.pragmatica.aether.slice.kvstore.BackupFixtures.FIXTURES;
import static org.assertj.core.api.Assertions.assertThat;


/// The backup document round-trips every backed-up key type exactly, filters runtime state out,
/// accepts only its own canonical rendering, and reports every malformed line precisely instead of
/// throwing.
class BackupEntryCodecTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    static final String INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1INST0";
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(BackupFixtures.codec());
    private static final long REVISION = 42L;

    private static final DirectiveReceiptKey RECEIPT = DirectiveReceiptKey.directiveReceiptKey(NodeId.nodeId("worker-9").unwrap());

    private static final DirectiveReceiptValue RECEIPT_VALUE = DirectiveReceiptValue.directiveReceiptValue("worker");

    private static final ArtifactBase ARTIFACT_BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();

    private static final NodeId NODE = NodeId.nodeId("node-1").unwrap();
    private static final int FIRST_ENTRY_LINE = 8;

    /// Cluster-state key types whose every entry is outside the backup (#420, RR-4): exempt from the round-trip
    /// fixture coverage, and pinned out by T11 instead.
    private static final Set<Class<?>> NEVER_BACKED_UP = Set.of(AetherKey.ArtifactVersionsKey.class,
                                                                AetherKey.ArtifactContentKey.class);

    @Nested
    class RoundTrip {
        /// Every [ClusterStateKey] type needs a fixture. A new cluster-state key with none fails HERE,
        /// by name — which is what keeps the codec's binding table and this coverage exhaustive.
        @Test
        void fixtures_coverEveryBackedUpKeyType() {
            var covered = FIXTURES.stream().map(fixture -> fixture.key()
                                                                  .getClass()).collect(Collectors.toSet());
            var missing = Arrays.stream(ClusterStateKey.class.getPermittedSubclasses())
                                .filter(type -> !NEVER_BACKED_UP.contains(type))
                                .filter(type -> !covered.contains(type))
                                .map(Class::getSimpleName)
                                .sorted()
                                .toList();

            assertThat(missing).as("backed-up key types without a round-trip fixture").isEmpty();
        }

        @Test
        void encode_thenDecode_restoresEveryEntryExactly() {
            var entries = fixtureMap();

            CODEC.encode(REVISION, entries)
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(entries))
                 .onSuccess(document -> assertThat(document.header()).isEqualTo(BackupEntryCodec.headerFor(REVISION,
                                                                                                           entries)));
        }

        /// Each type on its own, so a failure names the type rather than drowning in one big map.
        @Test
        void encode_thenDecode_restoresEachKeyTypeOnItsOwn() {
            var failures = FIXTURES.stream()
                                   .filter(fixture -> !roundTripsAlone(fixture))
                                   .map(fixture -> fixture.key()
                                                          .asString())
                                   .toList();

            assertThat(failures).as("fixtures that did not round-trip alone").isEmpty();
        }

        /// #1573: the rollback record — count, last rollback and the failed versions — survives a
        /// backup/restore, or a restored cluster would reset its rollback budget and could roll back onto
        /// a version it already recorded as failed. Carried over from the deleted KVStoreSerializerTest.
        @Test
        void encode_thenDecode_previousVersionRollbackRecord_preservesEveryField() {
            var base = ArtifactBase.artifactBase("com.example:svc").unwrap();
            var v1 = Version.version("1.0.0").unwrap();
            var v2 = Version.version("2.0.0").unwrap();
            var v3 = Version.version("3.0.0").unwrap();

            assertRoundTrips(PreviousVersionKey.previousVersionKey(base),
                             new PreviousVersionValue(base, v2, v1, 1000L, 2, 900L, List.of(v2, v3)));
        }

        @Test
        void encode_thenDecode_previousVersionWithoutFailedVersions_preservesTheEmptyList() {
            var base = ArtifactBase.artifactBase("com.example:svc").unwrap();

            assertRoundTrips(PreviousVersionKey.previousVersionKey(base),
                             PreviousVersionValue.previousVersionValue(base,
                                                                       Version.version("1.0.0").unwrap(),
                                                                       Version.version("2.0.0").unwrap()));
        }

        private void assertRoundTrips(AetherKey key, AetherValue value) {
            CODEC.encode(REVISION,
                         Map.of(key, value))
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.entries()).containsExactlyEntriesOf(Map.of(key, value)));
        }

        /// Byte-exact: the restored state renders to the identical document.
        @Test
        void encode_ofDecodedDocument_isByteIdentical() {
            var first = CODEC.encode(REVISION, fixtureMap()).unwrap();
            var second = CODEC.decode(first)
                              .flatMap(document -> CODEC.encode(document.header().revision(),
                                                                document.entries()))
                              .unwrap();

            assertThat(second).isEqualTo(first);
        }

        /// The value column carries the same bytes the KV store persists: `KVStore.makeSnapshot`
        /// encodes its map through `serializer.canonical()`, and `DurableRabiaPersistence` writes
        /// commands through the canonical serializer. Both must contain the backup's bytes verbatim.
        @Test
        void encodedValue_isEmbeddedVerbatimInTheCanonicalPutAndSnapshotBytes() {
            var fixture = fixtureOf(AppBlueprintKey.class);
            var backupBytes = valueBytes(CODEC.encode(REVISION,
                                                      Map.of(fixture.key(), fixture.value())).unwrap());
            var persisted = BackupFixtures.codec().canonical();
            var putBytes = persisted.encode(new KVCommand.Put<>(fixture.key(), fixture.value()));
            var snapshotBytes = persisted.encode(new HashMap<>(Map.of(fixture.key(), fixture.value())));

            assertThat(indexOf(putBytes, backupBytes)).as("backup value bytes inside the persisted Put").isNotNegative();
            assertThat(indexOf(snapshotBytes, backupBytes)).as("backup value bytes inside the KV snapshot")
                      .isNotNegative();
        }

        /// Handed a plain codec, the factory must still write canonical bytes. The value holds a set whose
        /// insertion order differs from the canonical order — the precondition proves the plain and
        /// canonical encodings really differ for it, so this test can see a missing `.canonical()`.
        @Test
        void backupEntryCodec_writesCanonicalBytes_whenGivenAPlainCodec() {
            var plain = BackupFixtures.codec();
            var value = unorderedBlueprintValue(plain);
            var key = AppBlueprintKey.appBlueprintKey(value.blueprint().id());

            assertThat(plain.encode(value)).as("precondition: plain and canonical bytes differ for this value")
                      .isNotEqualTo(plain.canonical().encode(value));
            var written = valueBytes(BackupEntryCodec.backupEntryCodec(plain)
                                                     .encode(REVISION,
                                                             Map.of(key, value))
                                                     .unwrap());

            assertThat(written).isEqualTo(plain.canonical().encode(value));
        }

        @Test
        void encode_escapesNewlinesAndBackslashes_soEveryEntryStaysOnOneLine() {
            var document = CODEC.encode(REVISION, fixtureMap()).unwrap();

            assertThat(entryLines(document)).hasSize(FIXTURES.size());
            assertThat(document).contains("\\nand a newline\\\\");
        }

        /// Before genesis there is no incarnation entry: the header carries incarnation 0, no lineage.
        @Test
        void header_roundTrips_forAnEmptyStore() {
            var header = BackupHeader.backupHeader("", 0L, "", 0L);

            CODEC.encode(0L,
                         Map.of())
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.header()).isEqualTo(header))
                 .onSuccess(document -> assertThat(document.entries()).isEmpty());
        }

        /// Position is `(incarnation, revision)`: a later incarnation is ahead however low its revision,
        /// because the revision restarts with every cold restart.
        @Test
        void isAhead_ordersByIncarnationThenRevision() {
            var restarted = BackupHeader.backupHeader("l", 2L, INCARNATION_ID, 5L);
            var beforeRestart = BackupHeader.backupHeader("l", 1L, INCARNATION_ID, 900L);
            var laterSameIncarnation = BackupHeader.backupHeader("l", 2L, INCARNATION_ID, 6L);

            assertThat(restarted.isAhead(beforeRestart)).isTrue();
            assertThat(beforeRestart.isAhead(restarted)).isFalse();
            assertThat(laterSameIncarnation.isAhead(restarted)).isTrue();
            assertThat(restarted.isAhead(restarted)).isFalse();
        }

        /// The header's lineage and incarnation are derived from the incarnation entry: a lineage in the
        /// header with no entry behind it is refused.
        @Test
        void decode_headerLineageWithoutAnIncarnationEntry_isRefused() {
            var document = seal(List.of("aether-kv-backup/1",
                                        "lineage=l",
                                        "incarnation=1",
                                        "revision=1",
                                        "incarnation-id=",
                                        "entries=0"));

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.HeaderEntryMismatch.class);
        }

        /// A document whose header and incarnation entry disagree has two incarnation sources: refused,
        /// not ordered by the wrong one.
        @Test
        void decode_headerDisagreeingWithTheIncarnationEntry_isRefused() {
            var original = CODEC.encode(REVISION, fixtureMap()).unwrap();
            var tampered = resealedFrom(original,
                                        line -> line.startsWith("incarnation=")
                                                ? "incarnation=9"
                                                : line);

            assertThat(failures(CODEC.decode(tampered))).singleElement()
                      .isInstanceOf(BackupError.HeaderEntryMismatch.class);
        }

        @Test
        void encode_derivesTheHeaderFromTheIncarnationEntry() {
            var document = CODEC.decode(CODEC.encode(REVISION, fixtureMap()).unwrap()).unwrap();
            var incarnation = (AetherValue.ClusterIncarnationValue) fixtureMap().get(AetherKey.ClusterIncarnationKey.clusterIncarnationKey());

            assertThat(document.header()).isEqualTo(BackupHeader.backupHeader(incarnation.lineageId(),
                                                                              incarnation.incarnation(),
                                                                              incarnation.incarnationId(),
                                                                              REVISION));
        }
    }

    @Nested
    class Filtering {
        /// Runtime keys and node-scoped config never reach the document. If a runtime key were
        /// reclassified as cluster state, the codec would try to back it up and this test would fail.
        @Test
        void encode_excludesRuntimeAndNodeScopedEntries() {
            var entries = new HashMap<AetherKey, AetherValue>(fixtureMap());

            entries.putAll(runtimeEntries());
            CODEC.encode(REVISION, entries)
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(fixtureMap()));
        }

        @Test
        void isBackedUp_isFalse_forEveryRuntimeFixture() {
            assertThat(runtimeEntries().keySet()).noneMatch(BackupEntryCodec::isBackedUp);
            assertThat(FIXTURES).allMatch(fixture -> BackupEntryCodec.isBackedUp(fixture.key()));
        }

        /// #420 T11 (design r13; run red at rc6 in `red-rows-420.md`): the encoded document has no artifact line.
        @Test
        void T11a_encode_hasNoArtifactLine() {
            var entries = artifactEntries();
            var encoded = CODEC.encode(REVISION, entries);

            assertThat(encoded.isSuccess()).as("PRECONDITION encode succeeds: " + encoded).isTrue();
            assertThat(entryLines(encoded.unwrap())).as("T11a the encoded document has no artifact line").isEmpty();
        }

        /// #420 T11: an old document with an artifact line is refused `KeyNotBackedUp`.
        @Test
        void T11b_decode_refusesAnArtifactLine() {
            var content = artifactContentFixture();
            var document = sealedDocument(line(content.value(),
                                               content.key().asString()));

            assertThat(failures(CODEC.decode(document))).as("T11b decode of a document with an artifact line is refused KeyNotBackedUp")
                      .singleElement()
                      .isInstanceOf(BackupError.KeyNotBackedUp.class);
        }

        /// #3860 round 3, writer kind K5 of `facts-f3860d` (the backup restore): `BackupRestoreCoordinator` puts every entry of the decoded document, whatever its
        /// key, so the only thing that keeps a directive receipt out of a restore is this codec. A `DirectiveReceiptKey` is a `RuntimeKey`, so encode drops it.
        @Test
        void receiptKey_encode_hasNoReceiptLine() {
            var encoded = CODEC.encode(REVISION, Map.of(RECEIPT, RECEIPT_VALUE));

            assertThat(encoded.isSuccess()).as("PRECONDITION encode succeeds: " + encoded).isTrue();
            assertThat(entryLines(encoded.unwrap())).as("the encoded document has no receipt line").isEmpty();
        }

        /// #3860 round 3, K5: a document that names a receipt is refused `UnrecognisedKey` (the parser knows only `ClusterStateKey` types), so a restore never reaches the put.
        @Test
        void receiptKey_decode_refusesAReceiptLine() {
            var document = sealedDocument(line(RECEIPT_VALUE, RECEIPT.asString()));

            assertThat(failures(CODEC.decode(document))).as("decode of a document with a receipt line is refused UnrecognisedKey")
                      .singleElement()
                      .isInstanceOf(BackupError.UnrecognisedKey.class);
        }

        /// #420 T11b, versions half: the same refusal for an `ArtifactVersionsKey` line, read directly.
        @Test
        void T11b_decode_refusesAnArtifactVersionsLine() {
            var versions = artifactVersionsFixture();
            var document = sealedDocument(line(versions.value(),
                                               versions.key().asString()));

            assertThat(failures(CODEC.decode(document))).as("T11b decode of a document with an artifact-versions line is refused KeyNotBackedUp")
                      .singleElement()
                      .isInstanceOf(BackupError.KeyNotBackedUp.class);
        }

        /// A hand-edited document cannot smuggle node-scoped state into a restore.
        @Test
        void decode_refusesANodeScopedConfigEntry() {
            var key = ConfigKey.forKey("orders.banner", NODE);
            var document = sealedDocument(line(ConfigValue.configValue("orders.banner", "x"), key.asString()));

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOfSatisfying(BackupError.KeyNotBackedUp.class,
                                              error -> assertThat(error.lineNumber()).isEqualTo(FIRST_ENTRY_LINE));
        }

        @Test
        void decode_refusesARuntimeKeyType() {
            var key = topicSubscriptionKey();
            var document = sealedDocument(line(TopicSubscriptionValue.topicSubscriptionValue(NODE), key.asString()));

            assertThat(failures(CODEC.decode(document))).singleElement().isInstanceOf(BackupError.UnrecognisedKey.class);
        }
    }

    @Nested
    class ValueTypeBinding {
        @Test
        void encode_refusesAValueOfTheWrongTypeForItsKey() {
            var entries = Map.<AetherKey, AetherValue> of(ApiKeyKey.apiKeyKey("key-1"),
                                                          LogLevelValue.logLevelValue("root", "INFO"),
                                                          SliceTargetKey.sliceTargetKey(ArtifactBase.artifactBase("org.example:orders-slice").unwrap()),
                                                          ConfigValue.configValue("k", "v"));

            assertThat(failures(CODEC.encode(REVISION, entries))).hasSize(2)
                      .allMatch(BackupError.ValueTypeRefused.class::isInstance);
        }

        /// #1573 N3: a malformed rollback record — its codec bytes cut short inside the new fields — is a typed
        /// ValueDecodingFailed naming the line, never a thrown exception (the deleted KVStoreSerializer threw
        /// NumberFormatException on `rollbackCount = "x"`).
        @Test
        void decode_malformedPreviousVersionValue_isATypedFailure() {
            var base = ArtifactBase.artifactBase("com.example:svc").unwrap();
            var v1 = Version.version("1.0.0").unwrap();
            var v2 = Version.version("2.0.0").unwrap();
            var bytes = BackupFixtures.codec()
                                      .canonical()
                                      .encode(new PreviousVersionValue(base,
                                                                       v2,
                                                                       v1,
                                                                       1000L,
                                                                       2,
                                                                       900L,
                                                                       List.of(v2)));
            var truncated = Arrays.copyOf(bytes, bytes.length - 4);
            var entry = Base64.getEncoder().encodeToString(truncated)
                      + " " + BackupEntryCodec.escape(PreviousVersionKey.previousVersionKey(base).asString());

            assertThat(failures(CODEC.decode(sealedDocument(entry)))).singleElement()
                      .isInstanceOf(BackupError.ValueDecodingFailed.class);
        }

        @Test
        void decode_refusesAValueOfTheWrongTypeForItsKey() {
            var document = sealedDocument(line(LogLevelValue.logLevelValue("root", "INFO"), "api-key/key-1"),
                                          line(ConfigValue.configValue("k", "v"),
                                               "slice-target/org.example:orders-slice"));

            assertThat(failures(CODEC.decode(document))).hasSize(2)
                      .allMatch(BackupError.ValueTypeMismatch.class::isInstance)
                      .extracting(cause -> ((BackupError.ValueTypeMismatch) cause).lineNumber())
                      .containsExactlyInAnyOrder(FIRST_ENTRY_LINE, FIRST_ENTRY_LINE + 1);
        }

        @Test
        void encode_acceptsTheBoundValueType() {
            var key = SliceTargetKey.sliceTargetKey(ArtifactBase.artifactBase("org.example:orders-slice").unwrap());
            var value = SliceTargetValue.sliceTargetValue(Version.version("1.0.0").unwrap(),
                                                          1,
                                                          TARGET_OWNER);

            assertThat(CODEC.encode(REVISION, Map.of(key, value)).isSuccess()).isTrue();
        }
    }

    /// #3303 A3b: the seed-offer and arc-waiver keys are bound by their PREFIXED parsers. A binding to `fromIdentity` would accept
    /// every entity key's full string (`orders/7` parses as an identity of all four), and every backup would be refused AmbiguousKey.
    @Nested
    class ArcBindings {
        private final EntitySeedOfferKey offerKey = EntitySeedOfferKey.entitySeedOfferKey("orders/by-customer", 5);
        private final EntityArcWaiverKey waiverKey = EntityArcWaiverKey.entityArcWaiverKey("orders/by-customer", 6);

        private final EntitySeedOfferValue offerValue = EntitySeedOfferValue.entitySeedOfferValue(3L,
                                                                                                  4L,
                                                                                                  9L,
                                                                                                  "00ff10ab",
                                                                                                  List.of(OfferEntry.offerEntry(6,
                                                                                                                                120L,
                                                                                                                                2L)));

        private final EntityArcWaiverValue waiverValue = EntityArcWaiverValue.entityArcWaiverValue(4L,
                                                                                                   WaiverCase.CANNOT_REPRODUCE,
                                                                                                   List.of("00ff10ab"));

        @Test
        void encode_thenDecode_roundTripsACheckpointAndBothArcKeysTogether() {
            var checkpointKey = EntityCheckpointKey.entityCheckpointKey("orders/by-customer", 5);
            var entries = Map.<AetherKey, AetherValue> of(checkpointKey,
                                                          EntityFoldCheckpointValue.entityFoldCheckpointValue(4_242L,
                                                                                                              "00ff10ab"),
                                                          offerKey,
                                                          offerValue,
                                                          waiverKey,
                                                          waiverValue);

            CODEC.encode(REVISION, entries)
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(entries));
        }

        @Test
        void parseCandidates_ofEachArcKey_isExactlyOne() {
            assertThat(BackupEntryCodec.parseCandidates(offerKey.asString())).containsExactly(offerKey);
            assertThat(BackupEntryCodec.parseCandidates(waiverKey.asString())).containsExactly(waiverKey);
        }

        @Test
        void parseCandidates_ofACheckpointKey_isNotClaimedByTheArcKeys() {
            var checkpointKey = EntityCheckpointKey.entityCheckpointKey("orders/by-customer", 5);

            assertThat(BackupEntryCodec.parseCandidates(checkpointKey.asString())).containsExactly(checkpointKey);
        }

        @Test
        void decode_refusesAnOfferKeyCarryingAWaiverValue() {
            var document = sealedDocument(line(waiverValue, offerKey.asString()));

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.ValueTypeMismatch.class);
        }

        @Test
        void encode_refusesAWaiverKeyCarryingAnOfferValue() {
            assertThat(failures(CODEC.encode(REVISION,
                                             Map.<AetherKey, AetherValue> of(waiverKey, offerValue)))).singleElement()
                      .isInstanceOf(BackupError.ValueTypeRefused.class);
        }
    }

    @Nested
    class CanonicalForm {
        @Test
        void decode_refusesSwappedEntryOrder() {
            var unsealed = new ArrayList<>(CODEC.encode(REVISION, fixtureMap()).unwrap().lines().toList());

            unsealed.remove(6);
            Collections.swap(unsealed, 6, 7);
            assertNonCanonical(seal(unsealed));
        }

        @Test
        void decode_refusesASignedRevision() {
            assertNonCanonical(resealed(line -> line.equals("revision=42")
                                                ? "revision=+42"
                                                : line));
        }

        @Test
        void decode_refusesASignedEntryCount() {
            assertNonCanonical(resealed(line -> line.startsWith("entries=")
                                                ? "entries=+" + line.substring("entries=".length())
                                                : line));
        }

        @Test
        void decode_refusesAZeroPaddedFormatVersion() {
            assertNonCanonical(resealed(line -> line.equals("aether-kv-backup/1")
                                                ? "aether-kv-backup/01"
                                                : line));
        }

        @Test
        void decode_refusesUnpaddedBase64() {
            var padded = FIXTURES.stream()
                                 .map(fixture -> line(fixture.value(),
                                                      fixture.key().asString()))
                                 .filter(entry -> entry.contains("= "))
                                 .findFirst()
                                 .orElseThrow();

            assertNonCanonical(sealedDocument(padded.replace("= ", " ").replace("= ", " ")));
        }

        /// Property: whatever a mutation of a valid document does, decode either refuses it or the
        /// decoded state renders back to exactly that document. Resealed, so the checksum is not what
        /// refuses — this exercises the canonical-form rule alone.
        @Test
        void decode_acceptsOnlyDocumentsThatReEncodeToThemselves() {
            var original = CODEC.encode(REVISION, fixtureMap()).unwrap();
            var lines = original.lines().toList();
            var mutations = List.<UnaryOperator<String>> of(line -> "+" + line,
                                                            line -> "0" + line,
                                                            line -> line + " ",
                                                            line -> " " + line,
                                                            line -> line.replace("=", ""),
                                                            line -> line.replace("=", "=0"),
                                                            line -> line.replace("/", "//"),
                                                            line -> line.toUpperCase(Locale.ROOT),
                                                            line -> line.replace(" ", "  "),
                                                            line -> line + "\r");
            var accepted = new ArrayList<String>();

            IntStream.range(0,
                            lines.size())
                     .filter(index -> index != 6)
                     .forEach(index -> mutations.forEach(mutation -> collectAccepted(resealedAt(lines, index, mutation),
                                                                                     accepted)));
            assertThat(accepted).as("mutated documents that decoded yet did not re-encode to themselves")
                      .allMatch(document -> CODEC.decode(document)
                                                 .flatMap(decoded -> CODEC.encode(decoded.header().revision(),
                                                                                  decoded.entries()))
                                                 .map(document::equals)
                                                 .or(false));
        }
    }

    @Nested
    class Integrity {
        /// A value corrupted into ANOTHER valid value decodes cleanly and is canonical — only the
        /// checksum can tell. The resealed control proves the same edit is otherwise accepted.
        @Test
        void decode_refusesAValueCorruptedIntoAnotherValidValue() {
            var key = ConfigKey.forKey("orders.banner");
            var original = CODEC.encode(REVISION,
                                        Map.of(key,
                                               ConfigValue.configValue("orders.banner", "genuine")))
                                .unwrap();
            var forged = original.replace(valueColumn(original),
                                          valueColumn(line(ConfigValue.configValue("orders.banner", "forged"), "")));

            assertThat(failures(CODEC.decode(forged))).singleElement().isInstanceOf(BackupError.ChecksumMismatch.class);
            assertThat(CODEC.decode(reseal(forged)).isSuccess()).as("control: the same edit with a recomputed checksum decodes")
                      .isTrue();
        }

        @Test
        void decode_truncatedDocument_isRefusedByTheChecksum() {
            var document = CODEC.encode(REVISION, fixtureMap()).unwrap();
            var truncated = document.substring(0,
                                               document.lastIndexOf('\n', document.length() - 2) + 1);

            assertThat(failures(CODEC.decode(truncated))).singleElement()
                      .isInstanceOf(BackupError.ChecksumMismatch.class);
        }
    }

    @Nested
    class Failures {
        @Test
        void decode_null_isATypedFailure() {
            assertThat(failures(CODEC.decode(null))).containsExactly(BackupError.General.MISSING_DOCUMENT);
        }

        @Test
        void decode_reportsEveryBadEntry_withItsLineNumber() {
            var good = FIXTURES.getFirst();
            var document = sealedDocument(line(good.value(),
                                               good.key().asString()),
                                          "!!!notbase64 config/orders.banner",
                                          line(good.value(), "no-such-section/x"),
                                          "missing-separator");
            var failures = failures(CODEC.decode(document));

            assertThat(failures).extracting(Cause::getClass)
                      .containsExactlyInAnyOrder(BackupError.ValueDecodingFailed.class,
                                                 BackupError.UnrecognisedKey.class,
                                                 BackupError.MalformedEntry.class);
            assertThat(failures).extracting(Cause::message)
                      .anyMatch(message -> message.startsWith("Line 9:"))
                      .anyMatch(message -> message.startsWith("Line 10:"))
                      .anyMatch(message -> message.startsWith("Line 11:"));
        }

        @Test
        void decode_entryCountMismatch_isRefused() {
            var fixture = FIXTURES.getFirst();
            var entry = line(fixture.value(),
                             fixture.key().asString());
            var document = seal(List.of("aether-kv-backup/1",
                                        "lineage=",
                                        "incarnation=0",
                                        "revision=1",
                                        "incarnation-id=",
                                        "entries=2",
                                        entry));

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.EntryCountMismatch.class);
        }

        @Test
        void decode_unsupportedFormatVersion_isRefused() {
            var document = resealed(line -> line.equals("aether-kv-backup/1")
                                            ? "aether-kv-backup/2"
                                            : line);

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.UnsupportedFormatVersion.class);
        }

        @Test
        void decode_missingHeader_namesEveryMissingField() {
            assertThat(failures(CODEC.decode(""))).hasSize(7).allMatch(BackupError.MissingHeaderLine.class::isInstance);
        }

        @Test
        void decode_malformedHeaderValues_areReported() {
            var document = seal(List.of("aether-kv-backup/1",
                                        "lineage=bad\\q",
                                        "incarnation=x",
                                        "revision=abc",
                                        "incarnation-id=bad\\q",
                                        "entries=-1"));

            assertThat(failures(CODEC.decode(document))).hasSize(5)
                      .allMatch(BackupError.MalformedHeaderValue.class::isInstance);
        }

        /// A key that parses but would re-render differently is not the key that was backed up.
        @Test
        void decode_nonCanonicalKey_isRefused() {
            var fixture = fixtureOf(ClusterConfigKey.class);
            var document = sealedDocument(line(fixture.value(), "cluster-config/000"));

            assertThat(failures(CODEC.decode(document))).singleElement().isInstanceOf(BackupError.NonCanonicalKey.class);
        }

        /// Bytes past the end of a value would be ignored by the binary reader; re-encoding catches them.
        @Test
        void decode_valueWithTrailingBytes_isRefused() {
            var fixture = FIXTURES.getFirst();
            var bytes = BackupFixtures.codec().canonical().encode(fixture.value());
            var padded = Arrays.copyOf(bytes, bytes.length + 1);
            var document = sealedDocument(Base64.getEncoder().encodeToString(padded) + " " + fixture.key().asString());

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.ValueNotCanonical.class);
        }

        @Test
        void decode_valueThatIsNotAKvValue_isRefused() {
            var bytes = BackupFixtures.codec().encode("just a string");
            var document = sealedDocument(Base64.getEncoder().encodeToString(bytes) + " config/orders.banner");

            assertThat(failures(CODEC.decode(document))).singleElement()
                      .isInstanceOf(BackupError.ValueDecodingFailed.class);
        }

        @Test
        void decode_duplicateKey_isRefused_atTheRepeatingLine() {
            var fixture = FIXTURES.getFirst();
            var entry = line(fixture.value(),
                             fixture.key().asString());

            assertThat(failures(CODEC.decode(sealedDocument(entry, entry)))).singleElement()
                      .isInstanceOfSatisfying(BackupError.DuplicateKey.class,
                                              error -> assertThat(error.lineNumber()).isEqualTo(FIRST_ENTRY_LINE + 1));
        }

        @Test
        void decode_invalidEscapeInKey_isRefused() {
            var fixture = FIXTURES.getFirst();
            var unescapedLine = line(fixture.value(), "") + "config/bad\\escape";

            assertThat(failures(CODEC.decode(sealedDocument(unescapedLine)))).singleElement()
                      .isInstanceOf(BackupError.MalformedEntry.class);
        }

        @Test
        void decode_refusedLine_printsTheKeyMasked() {
            var good = FIXTURES.getFirst().value();
            var key = "app-http.api-keys.planted-segment";
            var failures = failures(CODEC.decode(sealedDocument("!!!notbase64 config/" + key,
                                                                line(good, "config/" + key))));

            assertThat(failures).hasSize(2)
                      .extracting(Cause::message)
                      .allMatch(message -> message.contains("app-http.api-keys.<redacted>"))
                      .noneMatch(message -> message.contains("planted-segment"));
        }

        /// A damaged line may hold a piece of any entry, so no refusal prints a part of it: not the line, not a text that is no key.
        @Test
        void decode_damagedEntryLines_nameTheLine_notItsContent() {
            var good = FIXTURES.getFirst().value();
            var failures = failures(CODEC.decode(sealedDocument(MARKER,
                                                                line(good, "") + "config/" + MARKER + "\\escape",
                                                                line(good, MARKER),
                                                                "!!!notbase64 " + MARKER,
                                                                "!!!notbase64 config/a " + MARKER + " config/b")));

            assertNoMarker(failures);
            assertThat(failures).extracting(Cause::message)
                      .allMatch(message -> message.matches("(?s)Line (8|9|10|11|12): .*"))
                      .noneMatch(message -> message.contains("Illegal base64"));
        }

        @Test
        void decode_damagedHeader_namesTheField_notItsContent() {
            var damaged = seal(List.of("aether-kv-backup/" + MARKER,
                                       "lineage=" + MARKER + "\\q",
                                       "incarnation=" + MARKER,
                                       "revision=" + MARKER,
                                       "incarnation-id=" + MARKER + "\\q",
                                       "entries=" + MARKER));
            var wrongChecksum = sealedDocument().replaceFirst("sha256=.*", "sha256=" + MARKER);

            assertThat(failures(CODEC.decode(damaged))).hasSize(6);
            assertNoMarker(failures(CODEC.decode(damaged)));
            assertThat(failures(CODEC.decode(wrongChecksum))).singleElement()
                      .isInstanceOf(BackupError.ChecksumMismatch.class);
            assertNoMarker(failures(CODEC.decode(wrongChecksum)));
        }

        private static final String MARKER = "planted-content";

        private static void assertNoMarker(List<? extends Cause> failures) {
            assertThat(failures).isNotEmpty()
                      .noneMatch(cause -> cause.message()
                                               .contains(MARKER))
                      .noneMatch(cause -> cause.toString()
                                               .contains(MARKER));
        }

        /// Hostile input surfaces as a failure value, never as an exception out of `decode`.
        @Test
        void decode_hostileInput_neverThrows() {
            var inputs = List.of("\u0000\u0001",
                                 seal(List.of("aether-kv-backup/1",
                                              "lineage=",
                                              "incarnation=0",
                                              "revision=1",
                                              "incarnation-id=",
                                              "entries=1",
                                              " ")),
                                 seal(List.of("aether-kv-backup/1",
                                              "lineage=",
                                              "incarnation=0",
                                              "revision=1",
                                              "incarnation-id=",
                                              "entries=1",
                                              "AAAA slices/")),
                                 seal(List.of("aether-kv-backup/1",
                                              "lineage=",
                                              "incarnation=0",
                                              "revision=1",
                                              "incarnation-id=",
                                              "entries=1",
                                              "//// topic-sub/a/b/c/d/e")),
                                 "aether-kv-backup/99999999999\n");

            assertThat(inputs).allMatch(input -> Result.lift(() -> CODEC.decode(input))
                                                       .flatMap(result -> result)
                                                       .isFailure());
        }

        @Test
        void encode_valueWithoutARegisteredCodec_failsNamingEveryKey() {
            var bare = BackupEntryCodec.backupEntryCodec(FrameworkCodecs.frameworkCodecs());
            var failures = failures(bare.encode(REVISION, fixtureMap()));

            assertThat(failures).hasSize(FIXTURES.size()).allMatch(BackupError.ValueEncodingFailed.class::isInstance);
        }

        /// The generic guard: a key whose canonical string does not parse back to it is refused at
        /// encode. An empty config key renders as `config/`, which no parser accepts.
        @Test
        void encode_keyThatDoesNotParseBackToItself_isRefused() {
            var key = ConfigKey.forKey("");

            assertThat(failures(CODEC.encode(REVISION,
                                             Map.of(key,
                                                    ConfigValue.configValue("", "v"))))).singleElement()
                      .isInstanceOf(BackupError.KeyNotRoundTrippable.class);
        }

        /// Cluster-wide and node-scoped config keys use disjoint prefixes, so a cluster-wide key named
        /// like a node-scoped one — `node/a/b`, or even `config-node/a/b` — round-trips as itself.
        @Test
        void configKey_everyNonEmptyName_roundTripsThroughTheBackup() {
            var names = List.of("node/a/b", "node/node-1/orders.banner", "config-node/a/b", "config/x", "a", AWKWARD);
            var entries = names.stream()
                               .collect(Collectors.toMap(ConfigKey::forKey,
                                                         name -> (AetherValue) ConfigValue.configValue(name, "v")));

            CODEC.encode(REVISION,
                         Map.copyOf(entries))
                 .flatMap(CODEC::decode)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(document -> assertThat(document.entries()).containsExactlyInAnyOrderEntriesOf(entries));
            assertThat(names).allMatch(name -> ConfigKey.configKey(ConfigKey.forKey(name).asString())
                                                        .map(ConfigKey.forKey(name)::equals)
                                                        .or(false));
        }
    }

    // --- helpers ---
    private static Map<AetherKey, AetherValue> fixtureMap() {
        return FIXTURES.stream().collect(Collectors.toMap(Fixture::key,
                                                          Fixture::value,
                                                          (first, _) -> first,
                                                          LinkedHashMap::new));
    }

    /// The two artifact fixtures (#420 T11), keyed for `encode`. They are not in `FIXTURES`: those hold backed-up types.
    private static Map<AetherKey, AetherValue> artifactEntries() {
        return Stream.of(artifactContentFixture(), artifactVersionsFixture()).collect(Collectors.toMap(Fixture::key,
                                                                                                       Fixture::value,
                                                                                                       (first, _) -> first,
                                                                                                       LinkedHashMap::new));
    }

    private static Fixture artifactContentFixture() {
        return new Fixture(AetherKey.ArtifactContentKey.artifactContentKey(ARTIFACT_BASE, "1.0.0", "sources.jar"),
                           new AetherValue.ArtifactContentValue(1234L,
                                                                "d41d8cd98f00b204e9800998ecf8427e",
                                                                "da39a3ee5e6b4b0d3255bfef95601890afd80709",
                                                                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                                                                1_700_000_000_000L));
    }

    private static Fixture artifactVersionsFixture() {
        return new Fixture(AetherKey.ArtifactVersionsKey.artifactVersionsKey(ARTIFACT_BASE),
                           new AetherValue.ArtifactVersionsValue(List.of(new AetherValue.ArtifactVersionEntry("1.0.0",
                                                                                                              true),
                                                                         new AetherValue.ArtifactVersionEntry("1.1.0",
                                                                                                              false)),
                                                                 AetherValue.ArtifactVersionsValue.DEFAULT_MAX_LIVE));
    }

    private static Fixture fixtureOf(Class<?> keyType) {
        return FIXTURES.stream()
                       .filter(fixture -> keyType.isInstance(fixture.key()))
                       .findFirst()
                       .orElseThrow();
    }

    private static Map<AetherKey, AetherValue> runtimeEntries() {
        return Map.of(topicSubscriptionKey(),
                      TopicSubscriptionValue.topicSubscriptionValue(NODE),
                      ConfigKey.forKey("orders.banner", NODE),
                      ConfigValue.configValue("orders.banner", "node override"),
                      GossipKeyRotationKey.gossipKeyRotationKey(),
                      GossipKeyRotationValue.gossipKeyRotationValue(2, "k2", 1, "k1"),
                      AetherKey.Streams.StreamHolderKey.streamHolderKey(StreamUid.streamUid(1L, 2L),
                                                                        NODE,
                                                                        Artifact.artifact("org.example:orders-slice:1.2.3").unwrap(),
                                                                        1L)
                                                       .unwrap(),
                      AetherValue.Streams.StreamHolderValue.streamHolderValue(5L, 1L, Option.some("7")));
    }

    private static TopicSubscriptionKey topicSubscriptionKey() {
        return TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress("io.acme.inventory:stock-updates:2.0.0").unwrap(),
                                                         Artifact.artifact("org.example:orders-slice:1.2.3").unwrap(),
                                                         MethodName.methodName("onStock").unwrap(),
                                                         NODE);
    }

    /// A blueprint whose dependency set iterates in a non-canonical order under `codec`.
    private static AppBlueprintValue unorderedBlueprintValue(SliceCodec codec) {
        var dependencies = IntStream.range(0, 12)
                                    .mapToObj(index -> Artifact.artifact("org.example:dep-" + index + ":1.0.0").unwrap())
                                    .toList();
        var reversed = new ArrayList<>(dependencies);

        Collections.reverse(reversed);

        return Stream.of(dependencies, reversed)
                     .map(order -> blueprintValueWith(new LinkedHashSet<>(order)))
                     .filter(value -> !Arrays.equals(codec.encode(value),
                                                     codec.canonical().encode(value)))
                     .findFirst()
                     .orElseThrow();
    }

    private static AppBlueprintValue blueprintValueWith(LinkedHashSet<Artifact> dependencies) {
        var slice = ResolvedSlice.resolvedSlice(Artifact.artifact("org.example:orders-slice:1.2.3").unwrap(),
                                                1,
                                                1,
                                                false,
                                                dependencies)
                                 .unwrap();

        return AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap(),
                                                                                       List.of(slice)),
                                                   false,
                                                   AppBlueprintValue.NO_ATTEMPT,
                                                   Map.of(),
                                                   Map.of(slice.artifact(),
                                                          List.of(DurableResource.durableResource(DurableResource.ENTITY,
                                                                                                  "entities.order",
                                                                                                  "entities.order"))),
                                                   1L);
    }

    private static boolean roundTripsAlone(Fixture fixture) {
        return CODEC.encode(REVISION,
                            Map.of(fixture.key(),
                                   fixture.value()))
                    .flatMap(CODEC::decode)
                    .map(BackupDocument::entries)
                    .map(entries -> entries.equals(Map.of(fixture.key(),
                                                          fixture.value())))
                    .or(false);
    }

    private static String line(AetherValue value, String key) {
        return Base64.getEncoder().encodeToString(BackupFixtures.codec().canonical().encode(value))
             + " " + BackupEntryCodec.escape(key);
    }

    private static String valueColumn(String documentOrLine) {
        var last = documentOrLine.lines().toList().getLast();

        return last.substring(0, last.indexOf(' '));
    }

    private static byte[] valueBytes(String document) {
        return Base64.getDecoder().decode(valueColumn(document));
    }

    /// Header fields for `entries`, with a correct checksum, so a test exercises exactly the rule it names.
    private static String sealedDocument(String... entries) {
        return seal(Stream.concat(Stream.of("aether-kv-backup/1",
                                            "lineage=",
                                            "incarnation=0",
                                            "revision=1",
                                            "incarnation-id=",
                                            "entries=" + entries.length),
                                  Arrays.stream(entries))
                          .toList());
    }

    /// Joins `unsealed` (six header fields, then entries) with a correct `sha256=` line inserted.
    private static String seal(List<String> unsealed) {
        var lines = new ArrayList<>(unsealed);

        lines.add(Math.min(6, lines.size()),
                  "sha256=" + BackupEntryCodec.checksum(unsealed).unwrap());

        return lines.stream()
                    .collect(Collectors.joining("\n", "", "\n"));
    }

    private static String reseal(String document) {
        var lines = new ArrayList<>(document.lines().toList());

        lines.remove(6);

        return seal(lines);
    }

    /// `document` with `edit` applied to every line, then resealed.
    private static String resealedFrom(String document, UnaryOperator<String> edit) {
        var lines = new ArrayList<>(document.lines().toList());

        lines.remove(6);

        return seal(lines.stream().map(edit).toList());
    }

    /// The fixture document with `edit` applied to every line, then resealed.
    private static String resealed(UnaryOperator<String> edit) {
        var lines = new ArrayList<>(CODEC.encode(REVISION, fixtureMap()).unwrap().lines().toList());

        lines.remove(6);

        return seal(lines.stream().map(edit).toList());
    }

    private static String resealedAt(List<String> lines, int index, UnaryOperator<String> mutation) {
        var mutated = new ArrayList<>(lines);

        mutated.set(index,
                    mutation.apply(mutated.get(index)));
        mutated.remove(6);

        return seal(mutated);
    }

    private static void collectAccepted(String document, List<String> accepted) {
        CODEC.decode(document).onSuccess(_ -> accepted.add(document));
    }

    private static void assertNonCanonical(String document) {
        assertThat(failures(CODEC.decode(document))).singleElement()
                  .isInstanceOf(BackupError.NonCanonicalDocument.class);
    }

    private static List<String> entryLines(String document) {
        return document.lines()
                       .skip(7)
                       .toList();
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        return IntStream.rangeClosed(0, haystack.length - needle.length)
                        .filter(start -> Arrays.equals(haystack, start, start + needle.length, needle, 0, needle.length))
                        .findFirst()
                        .orElse(-1);
    }

    /// The PRECONDITION of `singleCandidate`'s default arm: the codec routes a key line by the one prefix it starts with, so
    /// no key type's prefix may be a prefix of another type's. If two overlapped, one line would have two candidates and the
    /// arm the real bindings cannot reach would become reachable. Reads every cluster-state key type's `PREFIX` constants
    /// (`*_PREFIX` where a type has several), so a new key type is covered without a seam in the codec.
    @Test
    void keyPrefixes_noPrefixIsAPrefixOfAnotherKeyTypes() {
        var byType = prefixesByType();

        assertThat(byType.keySet().stream().map(Class::getSimpleName).toList()).as("every cluster-state key type declares a prefix")
                  .hasSameSizeAs(ClusterStateKey.class.getPermittedSubclasses());
        assertThat(overlappingPairs(byType)).as("key-type prefix pairs where one is a prefix of the other").isEmpty();
    }

    /// Instrument check for the pin above: the detector does flag an overlap and ignores an unrelated pair.
    @Test
    void overlappingPairs_namesTheOverlappingPair_andOnlyThat() {
        var overlapping = overlappingPairs(Map.of(SliceTargetKey.class,
                                                  List.of("a/"),
                                                  AppBlueprintKey.class,
                                                  List.of("a/b/")));
        var disjoint = overlappingPairs(Map.of(SliceTargetKey.class, List.of("a/"), AppBlueprintKey.class, List.of("b/")));

        assertThat(overlapping).hasSize(1);
        assertThat(overlapping.getFirst()).contains("SliceTargetKey")
                  .contains("AppBlueprintKey")
                  .contains("\"a/\"")
                  .contains("\"a/b/\"");
        assertThat(disjoint).isEmpty();
    }

    private static Map<Class<?>, List<String>> prefixesByType() {
        return Arrays.stream(ClusterStateKey.class.getPermittedSubclasses()).collect(Collectors.toMap(type -> type,
                                                                                                      BackupEntryCodecTest::prefixConstants));
    }

    private static List<String> prefixConstants(Class<?> type) {
        var declared = Arrays.stream(type.getDeclaredFields())
                             .filter(field -> Modifier.isStatic(field.getModifiers()) && field.getType() == String.class)
                             .filter(field -> field.getName()
                                                   .endsWith("PREFIX"))
                             .toList();
        var plain = declared.stream().filter(field -> field.getName()
                                                           .equals("PREFIX")).toList();

        return (plain.isEmpty()
                ? declared
                : plain).stream()
                        .map(BackupEntryCodecTest::constantValue)
                        .toList();
    }

    private static String constantValue(Field field) {
        field.setAccessible(true);

        return Result.lift(() -> (String) field.get(null)).fold(_ -> "", value -> value);
    }

    private static List<String> overlappingPairs(Map<Class<?>, List<String>> byType) {
        return byType.entrySet()
                     .stream()
                     .flatMap(left -> byType.entrySet()
                                            .stream()
                                            .filter(right -> left.getKey() != right.getKey())
                                            .flatMap(right -> overlapsOf(left, right)))
                     .toList();
    }

    private static Stream<String> overlapsOf(Map.Entry<Class<?>, List<String>> left,
                                             Map.Entry<Class<?>, List<String>> right) {
        return left.getValue()
                   .stream()
                   .flatMap(a -> right.getValue()
                                      .stream()
                                      .filter(b -> a.startsWith(b))
                                      .map(b -> "%s \"%s\" starts with %s \"%s\"".formatted(left.getKey()
                                                                                                .getSimpleName(),
                                                                                            a,
                                                                                            right.getKey()
                                                                                                 .getSimpleName(),
                                                                                            b)));
    }

    private static List<Cause> failures(Result<?> result) {
        return result.fold(BackupEntryCodecTest::leaves, _ -> List.of());
    }

    /// The individual causes inside any nesting of composites.
    private static List<Cause> leaves(Cause cause) {
        var parts = cause.stream().toList();

        return parts.equals(List.of(cause))
               ? parts
               : parts.stream()
                      .flatMap(part -> leaves(part).stream())
                      .toList();
    }
}
