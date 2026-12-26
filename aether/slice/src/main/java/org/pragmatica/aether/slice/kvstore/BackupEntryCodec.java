// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey.AlertThresholdKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyAuditKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AutoHealStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeIdHighWaterKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentEngineKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionRecoveryKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityArcWaiverKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntitySeedOfferKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ObservabilityConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.PreviousVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskPauseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AlertThresholdValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyAuditValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeIdHighWaterValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngineValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionRecoveryValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ObservabilityConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PreviousVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskPauseValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.parse.Text;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.SliceCodec;

import static org.pragmatica.config.toml.PrintedKey.printedKey;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// The KV backup document: what a whole-cluster cold restart restores after consensus starts from
/// zero. It holds cluster-specific state only — entries whose key is a
/// [ClusterStateKey][AetherKey.ClusterStateKey] that [backs up][AetherKey.ClusterStateKey#isBackedUp];
/// runtime state is filtered out on encode and refused on decode.
///
/// Layout, one entry per line after a seven-line header:
///
/// ```
/// aether-kv-backup/1
/// lineage=<escaped cluster lineage id>
/// incarnation=<long>
/// revision=<long, the KV committed revision within that incarnation>
/// incarnation-id=<escaped incarnation id>
/// entries=<count>
/// sha256=<lowercase hex SHA-256 of every OTHER line of the document>
/// <base64 of the value's generated binary codec> <escaped canonical key string>
/// ```
///
/// The key is its readable [AetherKey#asString] form, so a document can be inspected and grepped. The
/// value is the bytes of the generated `@Codec`, wire-tag pinned in `SystemTags`, written through the
/// canonical codec — the same encoding the KV snapshot and the persisted command log use — so a value
/// round-trips losslessly without a second, hand-written grammar. Escaping covers only `\`, newline and
/// carriage return: enough to keep one entry on one line. Entries are sorted by key.
///
/// **There is exactly one valid rendering of any state.** Decoding accepts only that rendering: the
/// decoded state must re-encode to the identical document, so `+7`, `01`, unpadded base64, reordered
/// entries and every other spelling a lenient parser would tolerate are refused. On top of that the
/// checksum refuses a document ACCIDENTALLY corrupted after it was written — including a value corrupted
/// into another value that still decodes. It is not a tamper guard: anyone who edits the document can
/// recompute it. Each key type is bound to the one value type it holds, in
/// both directions. Every entry is checked and every entry failure is reported with its line number.
public record BackupEntryCodec(SliceCodec codec) {
    public static final int FORMAT_VERSION = 1;
    private static final String MAGIC = "aether-kv-backup/";
    private static final String LINEAGE = "lineage=";
    private static final String NO_LINEAGE = "";
    private static final long NO_INCARNATION = 0L;
    private static final String NO_INCARNATION_ID = "";
    private static final String INCARNATION = "incarnation=";
    private static final String REVISION = "revision=";
    private static final String INCARNATION_ID = "incarnation-id=";
    private static final String ENTRIES = "entries=";
    private static final String CHECKSUM = "sha256=";
    private static final int CHECKSUM_LINE = 6;
    private static final int HEADER_LINES = 7;
    private static final String SEPARATOR = " ";

    private static final Comparator<Map.Entry<AetherKey, AetherValue>> BY_KEY = Comparator.comparing(BackupEntryCodec::keyString);

    /// One binding per key type a backup can hold or must name when refusing: the value type it holds and the
    /// parser accepting only its own prefix. `BackupEntryCodecTest` requires a round-tripping fixture for every
    /// backed-up [ClusterStateKey][AetherKey.ClusterStateKey] type. The DHT keys (D3: sweep stamp, delete log,
    /// encryption marker, artifact pointer) are bound AND backed up. The two artifact keys (#420) are bound but not
    /// backed up: `decodeKey` finds an old document's artifact line here, then refuses it `KeyNotBackedUp`
    /// instead of failing it as an unknown key.
    private static final List<KeyBinding> BINDINGS = List.of(KeyBinding.keyBinding(SliceTargetKey.class,
                                                                                   SliceTargetValue.class,
                                                                                   SliceTargetKey::sliceTargetKey),
                                                             KeyBinding.keyBinding(AppBlueprintKey.class,
                                                                                   AppBlueprintValue.class,
                                                                                   AppBlueprintKey::appBlueprintKey),
                                                             KeyBinding.keyBinding(AetherKey.ArtifactVersionsKey.class,
                                                                                   AetherValue.ArtifactVersionsValue.class,
                                                                                   AetherKey.ArtifactVersionsKey::artifactVersionsKey),
                                                             KeyBinding.keyBinding(AetherKey.ArtifactContentKey.class,
                                                                                   AetherValue.ArtifactContentValue.class,
                                                                                   AetherKey.ArtifactContentKey::artifactContentKey),
                                                             KeyBinding.keyBinding(DeploymentOutcomeKey.class,
                                                                                   DeploymentOutcomeValue.class,
                                                                                   DeploymentOutcomeKey::deploymentOutcomeKey),
                                                             KeyBinding.keyBinding(VersionRoutingKey.class,
                                                                                   VersionRoutingValue.class,
                                                                                   VersionRoutingKey::versionRoutingKey),
                                                             KeyBinding.keyBinding(DeploymentKey.class,
                                                                                   DeploymentValue.class,
                                                                                   DeploymentKey::parseDeploymentKey),
                                                             KeyBinding.keyBinding(PreviousVersionKey.class,
                                                                                   PreviousVersionValue.class,
                                                                                   PreviousVersionKey::previousVersionKey),
                                                             KeyBinding.keyBinding(LogLevelKey.class,
                                                                                   LogLevelValue.class,
                                                                                   LogLevelKey::logLevelKey),
                                                             KeyBinding.keyBinding(ObservabilityConfigKey.class,
                                                                                   ObservabilityConfigValue.class,
                                                                                   ObservabilityConfigKey::observabilityConfigKey),
                                                             KeyBinding.keyBinding(AlertThresholdKey.class,
                                                                                   AlertThresholdValue.class,
                                                                                   AlertThresholdKey::alertThresholdKey),
                                                             KeyBinding.keyBinding(ConfigKey.class,
                                                                                   ConfigValue.class,
                                                                                   ConfigKey::configKey),
                                                             KeyBinding.keyBinding(SchemaVersionKey.class,
                                                                                   SchemaVersionValue.class,
                                                                                   key -> SchemaVersionKey.schemaVersionKey(key,
                                                                                                                            true)),
                                                             KeyBinding.keyBinding(CommunityKey.class,
                                                                                   CommunityValue.class,
                                                                                   CommunityKey::parseCommunityKey),
                                                             KeyBinding.keyBinding(ClusterConfigKey.class,
                                                                                   ClusterConfigValue.class,
                                                                                   ClusterConfigKey::clusterConfigKey),
                                                             KeyBinding.keyBinding(StreamConfigKey.class,
                                                                                   StreamConfigValue.class,
                                                                                   key -> StreamConfigKey.streamConfigKey(key,
                                                                                                                          true)),
                                                             KeyBinding.keyBinding(ApiKeyKey.class,
                                                                                   ApiKeyValue.class,
                                                                                   ApiKeyKey::parseApiKeyKey),
                                                             KeyBinding.keyBinding(ApiKeyAuditKey.class,
                                                                                   ApiKeyAuditValue.class,
                                                                                   ApiKeyAuditKey::parseApiKeyAuditKey),
                                                             KeyBinding.keyBinding(AutoHealStateKey.class,
                                                                                   AutoHealStateValue.class,
                                                                                   AutoHealStateKey::autoHealStateKey),
                                                             KeyBinding.keyBinding(NodeIdHighWaterKey.class,
                                                                                   NodeIdHighWaterValue.class,
                                                                                   NodeIdHighWaterKey::nodeIdHighWaterKey),
                                                             KeyBinding.keyBinding(BlueprintStreamBindingsKey.class,
                                                                                   BlueprintStreamBindingsValue.class,
                                                                                   BlueprintStreamBindingsKey::blueprintStreamBindingsKey),
                                                             KeyBinding.keyBinding(EntityCheckpointKey.class,
                                                                                   EntityFoldCheckpointValue.class,
                                                                                   EntityCheckpointKey::entityCheckpointKey),
    // The PREFIXED parsers, never fromIdentity: that one is prefix-less and accepts the
    // other entity keys' full strings, so every entity key would parse as AmbiguousKey.
                                                             KeyBinding.keyBinding(EntitySeedOfferKey.class,
                                                                                   EntitySeedOfferValue.class,
                                                                                   EntitySeedOfferKey::entitySeedOfferKey),
                                                             KeyBinding.keyBinding(EntityArcWaiverKey.class,
                                                                                   EntityArcWaiverValue.class,
                                                                                   EntityArcWaiverKey::entityArcWaiverKey),
                                                             KeyBinding.keyBinding(ScheduledTaskPauseKey.class,
                                                                                   ScheduledTaskPauseValue.class,
                                                                                   ScheduledTaskPauseKey::scheduledTaskPauseKey),
                                                             KeyBinding.keyBinding(ClusterIncarnationKey.class,
                                                                                   ClusterIncarnationValue.class,
                                                                                   ClusterIncarnationKey::clusterIncarnationKey),
                                                             KeyBinding.keyBinding(DeploymentEngineKey.class,
                                                                                   DeploymentEngineValue.class,
                                                                                   DeploymentEngineKey::deploymentEngineKey),
                                                             KeyBinding.keyBinding(StreamPartitionRecoveryKey.class,
                                                                                   StreamPartitionRecoveryValue.class,
                                                                                   StreamPartitionRecoveryKey::streamPartitionRecoveryKey),
                                                             KeyBinding.keyBinding(AetherKey.GlobalGcSweepKey.class,
                                                                                   AetherValue.GlobalGcSweepValue.class,
                                                                                   AetherKey.GlobalGcSweepKey::globalGcSweepKey),
                                                             KeyBinding.keyBinding(AetherKey.GlobalDeleteLogKey.class,
                                                                                   AetherValue.GlobalDeleteLogValue.class,
                                                                                   AetherKey.GlobalDeleteLogKey::globalDeleteLogKey),
                                                             KeyBinding.keyBinding(AetherKey.EncryptionMarkerKey.class,
                                                                                   AetherValue.EncryptionMarkerValue.class,
                                                                                   AetherKey.EncryptionMarkerKey::encryptionMarkerKey),
                                                             KeyBinding.keyBinding(AetherKey.EncryptionMarkerCoveredKey.class,
                                                                                   AetherValue.EncryptionMarkerCoveredValue.class,
                                                                                   AetherKey.EncryptionMarkerCoveredKey::encryptionMarkerCoveredKey),
                                                             KeyBinding.keyBinding(AetherKey.ArtifactPointerKey.class,
                                                                                   AetherValue.ArtifactPointerValue.class,
                                                                                   AetherKey.ArtifactPointerKey::artifactPointerKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.StreamNameIndexKey.class,
                                                                                   AetherValue.Streams.StreamNameIndexValue.class,
                                                                                   AetherKey.Streams.StreamNameIndexKey::streamNameIndexKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.StreamDefKey.class,
                                                                                   AetherValue.Streams.StreamDefValue.class,
                                                                                   AetherKey.Streams.StreamDefKey::streamDefKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.PartitionMetaKey.class,
                                                                                   AetherValue.Streams.PartitionMetaValue.class,
                                                                                   AetherKey.Streams.PartitionMetaKey::partitionMetaKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.DeclaredLossKey.class,
                                                                                   AetherValue.Streams.DeclaredLossValue.class,
                                                                                   AetherKey.Streams.DeclaredLossKey::declaredLossKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.CursorKey.class,
                                                                                   AetherValue.Streams.CursorValue.class,
                                                                                   AetherKey.Streams.CursorKey::cursorKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.ConsumerGroupKey.class,
                                                                                   AetherValue.Streams.ConsumerGroupValue.class,
                                                                                   AetherKey.Streams.ConsumerGroupKey::consumerGroupKey),
                                                             KeyBinding.keyBinding(AetherKey.Streams.EntityCheckpointKey.class,
                                                                                   AetherValue.Streams.EntityCheckpointValue.class,
                                                                                   AetherKey.Streams.EntityCheckpointKey::entityCheckpointKey));

    private static final Map<Class<?>, Class<?>> VALUE_TYPES = BINDINGS.stream().collect(Collectors.toMap(KeyBinding::keyType,
                                                                                                          KeyBinding::valueType));

    /// `codec` must carry every value type a backed-up key can hold — in a node, the assembled node
    /// codec. Values are written through its canonical form so collection order cannot vary the bytes.
    public static BackupEntryCodec backupEntryCodec(SliceCodec codec) {
        return new BackupEntryCodec(codec.canonical());
    }

    /// Whether an entry under `key` belongs in a backup.
    public static boolean isBackedUp(AetherKey key) {
        return key instanceof ClusterStateKey clusterState && clusterState.isBackedUp();
    }

    /// Render the backed-up subset of `entries`. Fails, naming every offending key, if a value cannot
    /// be encoded, is not the type its key holds, or a key would not parse back to itself — a backup
    /// that cannot be restored as taken is refused at the moment it is taken, not discovered at restore.
    ///
    /// The header's lineage, incarnation and incarnation id are DERIVED from the [ClusterIncarnationKey] entry, so
    /// a document has one incarnation source; `revision` is the caller's (the KV committed revision). A
    /// state with no incarnation entry (before genesis) carries incarnation 0 and an empty lineage and incarnation id.
    public Result<String> encode(long revision, Map<AetherKey, AetherValue> entries) {
        var header = headerFor(revision, entries);

        return Result.allOf(entries.entrySet()
                                   .stream()
                                   .filter(BackupEntryCodec::isBackedUpEntry)
                                   .sorted(BY_KEY)
                                   .map(this::encodeEntry)
                                   .toList()).flatMap(lines -> seal(header, lines));
    }

    /// The length of `key`'s rendered entry line — an upper bound on the value's binary size (the line
    /// carries it as base64). A restore sizes its consensus batches by it.
    public Result<Integer> entrySize(AetherKey key, AetherValue value) {
        return encodeEntry(Map.entry(key, value)).map(String::length);
    }

    /// The header a state renders with: lineage, incarnation and incarnation id from its incarnation entry.
    public static BackupHeader headerFor(long revision, Map<AetherKey, AetherValue> entries) {
        return incarnationOf(entries).map(value -> BackupHeader.backupHeader(value.lineageId(),
                                                                             value.incarnation(),
                                                                             value.incarnationId(),
                                                                             revision))
                            .or(() -> BackupHeader.backupHeader(NO_LINEAGE, NO_INCARNATION, NO_INCARNATION_ID, revision));
    }

    private static Option<ClusterIncarnationValue> incarnationOf(Map<AetherKey, AetherValue> entries) {
        return option(entries.get(ClusterIncarnationKey.clusterIncarnationKey())).filter(ClusterIncarnationValue.class::isInstance)
                     .map(ClusterIncarnationValue.class::cast);
    }

    /// Parse a document produced by [#encode], and only such a document. Header faults and a checksum
    /// mismatch fail fast; entry faults are collected so the failure names every bad line at once.
    public Result<BackupDocument> decode(String document) {
        return option(document).toResult(BackupError.General.MISSING_DOCUMENT)
                     .flatMap(this::decodeDocument);
    }

    /// The entry section of a rendered document — everything after the header. Two documents with the
    /// same entry section back up the same state, whatever their headers say; a backup writer uses this
    /// to skip a commit when only the revision moved.
    public static String entrySection(String document) {
        return document.lines()
                       .skip(HEADER_LINES)
                       .collect(Collectors.joining("\n"));
    }

    /// Header of a backup document: which cluster history it belongs to (`lineageId`, from the committed
    /// cluster incarnation key) and how far along it is. Position is `(incarnation, revision)` compared
    /// lexicographically: the KV revision restarts with every cold restart, and the incarnation — raised
    /// by every restore — dominates it. `incarnationId` names the incarnation that wrote it (#1533): two
    /// incarnation ids at one `(lineage, incarnation)` are a fork, not a position.
    public record BackupHeader(String lineageId, long incarnation, String incarnationId, long revision) {
        public static BackupHeader backupHeader(String lineageId,
                                                long incarnation,
                                                String incarnationId,
                                                long revision) {
            return new BackupHeader(lineageId, incarnation, incarnationId, revision);
        }

        /// Strictly further along than `other`, by `(incarnation, revision)`.
        public boolean isAhead(BackupHeader other) {
            return incarnation != other.incarnation
                   ? incarnation > other.incarnation
                   : revision > other.revision;
        }

        public boolean isSameLineage(BackupHeader other) {
            return lineageId.equals(other.lineageId);
        }

        /// The same lineage and incarnation written under a DIFFERENT incarnation id — two clusters that
        /// reached this incarnation independently.
        public boolean isForkOf(BackupHeader other) {
            return isSameLineage(other)
                   && incarnation == other.incarnation
                   && !incarnationId.equals(other.incarnationId);
        }
    }

    public record BackupDocument(BackupHeader header, Map<AetherKey, AetherValue> entries) {
        public static BackupDocument backupDocument(BackupHeader header, Map<AetherKey, AetherValue> entries) {
            return new BackupDocument(header, Map.copyOf(entries));
        }

        /// Counts the entries: a printed document holds no stored value.
        @Override
        public String toString() {
            return "BackupDocument[header=" + header + ", entries=" + entries.size() + "]";
        }
    }

    /// Every way a document can fail to encode or decode. Line numbers are 1-based document lines. A refusal of a line names its
    /// number, the reason and at most the key in its printed form, never the text of the line.
    public sealed interface BackupError extends Cause {
        enum General implements BackupError {
            MISSING_DOCUMENT("No backup document was supplied"),
            VALUE_NOT_BASE64("the text is not Base64");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        record ValueEncodingFailed(String key, Cause origin, String message) implements BackupError, Cause.Wrapped {
            static final Fn2<ValueEncodingFailed, String, Cause> FACTORY = Causes.forTwoValues("Value of '%s' could not be encoded: %s",
                                                                                               ValueEncodingFailed::new);
        }

        record KeyNotRoundTrippable(String key, String message) implements BackupError {
            static final Fn1<KeyNotRoundTrippable, String> FACTORY = Causes.forOneValue("Key '%s' does not parse back to itself from its canonical string",
                                                                                        KeyNotRoundTrippable::new);
        }

        record ValueTypeRefused(String key, String valueType, String message) implements BackupError {
            static final Fn2<ValueTypeRefused, String, String> FACTORY = Causes.forTwoValues("Key '%s' does not hold a %s",
                                                                                             ValueTypeRefused::new);
        }

        record ChecksumUnavailable(Cause origin, String message) implements BackupError, Cause.Wrapped {
            static final Fn1<ChecksumUnavailable, Cause> FACTORY = Causes.forOneValue("SHA-256 is unavailable: %s",
                                                                                      ChecksumUnavailable::new);
        }

        record MissingHeaderLine(int lineNumber, String expected, String message) implements BackupError {
            static final Fn2<MissingHeaderLine, Integer, String> FACTORY = Causes.forTwoValues("Line %d: expected header field '%s'",
                                                                                               MissingHeaderLine::new);
        }

        record MalformedHeaderValue(int lineNumber, String field, String message) implements BackupError {
            static final Fn2<MalformedHeaderValue, Integer, String> FACTORY = Causes.forTwoValues("Line %d: malformed value of header field '%s'",
                                                                                                  MalformedHeaderValue::new);
        }

        record UnsupportedFormatVersion(int version, String message) implements BackupError {
            static final Fn1<UnsupportedFormatVersion, Integer> FACTORY = Causes.forOneValue("Unsupported backup format version %d",
                                                                                             UnsupportedFormatVersion::new);
        }

        record ChecksumMismatch(String computed, String message) implements BackupError {
            static final Fn1<ChecksumMismatch, String> FACTORY = Causes.forOneValue("Checksum mismatch: the document hashes to %s, which is not the checksum its header declares",
                                                                                    ChecksumMismatch::new);
        }

        record EntryCountMismatch(int declared, int found, String message) implements BackupError {
            static final Fn2<EntryCountMismatch, Integer, Integer> FACTORY = Causes.forTwoValues("Header declares %d entries but the document holds %d",
                                                                                                 EntryCountMismatch::new);
        }

        record MalformedEntry(int lineNumber, String reason, String message) implements BackupError {
            static final Fn2<MalformedEntry, Integer, String> FACTORY = Causes.forTwoValues("Line %d: malformed entry: %s",
                                                                                            MalformedEntry::new);
        }

        record UnrecognisedKey(int lineNumber, String message) implements BackupError {
            static final Fn1<UnrecognisedKey, Integer> FACTORY = Causes.forOneValue("Line %d: the key is not of a backed-up key type",
                                                                                    UnrecognisedKey::new);
        }

        record AmbiguousKey(int lineNumber, String key, String message) implements BackupError {
            static final Fn2<AmbiguousKey, Integer, String> FACTORY = Causes.forTwoValues("Line %d: '%s' parses as more than one key type",
                                                                                          AmbiguousKey::new);
        }

        record NonCanonicalKey(int lineNumber, String key, String message) implements BackupError {
            static final Fn2<NonCanonicalKey, Integer, String> FACTORY = Causes.forTwoValues("Line %d: '%s' is not in canonical form",
                                                                                             NonCanonicalKey::new);
        }

        record KeyNotBackedUp(int lineNumber, String key, String message) implements BackupError {
            static final Fn2<KeyNotBackedUp, Integer, String> FACTORY = Causes.forTwoValues("Line %d: '%s' is runtime state and is never restored",
                                                                                            KeyNotBackedUp::new);
        }

        record ValueDecodingFailed(int lineNumber, String key, Cause origin, String message) implements BackupError, Cause.Wrapped {
            static final Fn3<ValueDecodingFailed, Integer, String, Cause> FACTORY = Causes.forThreeValues("Line %d: value of '%s' could not be decoded: %s",
                                                                                                          ValueDecodingFailed::new);
        }

        record ValueNotCanonical(int lineNumber, String key, String message) implements BackupError {
            static final Fn2<ValueNotCanonical, Integer, String> FACTORY = Causes.forTwoValues("Line %d: value of '%s' does not re-encode to the stored bytes",
                                                                                               ValueNotCanonical::new);
        }

        record ValueTypeMismatch(int lineNumber, String key, String valueType, String message) implements BackupError {
            static final Fn3<ValueTypeMismatch, Integer, String, String> FACTORY = Causes.forThreeValues("Line %d: key '%s' does not hold a %s",
                                                                                                         ValueTypeMismatch::new);
        }

        /// Names the type of the failure, not its text: that text may quote the value.
        record ValueUndecodable(String failure, String message) implements BackupError {
            static final Fn1<ValueUndecodable, String> FACTORY = Causes.forOneValue("the bytes do not decode (%s)",
                                                                                    ValueUndecodable::new);
        }

        record NotAKvValue(String decodedType, String message) implements BackupError {
            static final Fn1<NotAKvValue, String> FACTORY = Causes.forOneValue("Decoded a %s, which is not a KV value",
                                                                               NotAKvValue::new);
        }

        record DuplicateKey(int lineNumber, String key, String message) implements BackupError {
            static final Fn2<DuplicateKey, Integer, String> FACTORY = Causes.forTwoValues("Line %d: key '%s' appears more than once",
                                                                                          DuplicateKey::new);
        }

        record HeaderEntryMismatch(String header, String entry, String message) implements BackupError {
            static final Fn2<HeaderEntryMismatch, String, String> FACTORY = Causes.forTwoValues("The header says lineage@incarnation/incarnation-id %s but the incarnation entry says %s",
                                                                                                HeaderEntryMismatch::new);
        }

        record NonCanonicalDocument(int lineNumber, String message) implements BackupError {
            static final Fn1<NonCanonicalDocument, Integer> FACTORY = Causes.forOneValue("Line %d: the document is not in canonical form",
                                                                                         NonCanonicalDocument::new);
        }
    }

    private record KeyBinding(Class<? extends ClusterStateKey> keyType,
                              Class<? extends AetherValue> valueType,
                              Fn1<Result<? extends ClusterStateKey>, String> parser) {
        static KeyBinding keyBinding(Class<? extends ClusterStateKey> keyType,
                                     Class<? extends AetherValue> valueType,
                                     Fn1<Result<? extends ClusterStateKey>, String> parser) {
            return new KeyBinding(keyType, valueType, parser);
        }
    }

    private record ParsedHeader(BackupHeader header, int declaredEntries, String checksum) {
        static ParsedHeader parsedHeader(BackupHeader header, int declaredEntries, String checksum) {
            return new ParsedHeader(header, declaredEntries, checksum);
        }
    }

    private record EncodedValue(AetherValue value, byte[] bytes) {
        static EncodedValue encodedValue(AetherValue value, byte[] bytes) {
            return new EncodedValue(value, bytes);
        }
    }

    private record NumberedEntry(int lineNumber, AetherKey key, AetherValue value) {
        static NumberedEntry numberedEntry(int lineNumber, AetherKey key, AetherValue value) {
            return new NumberedEntry(lineNumber, key, value);
        }
    }

    // --- encode ---
    private Result<String> encodeEntry(Map.Entry<AetherKey, AetherValue> entry) {
        return Result.all(ensureRoundTrips(entry.getKey()),
                          ensureHeldType(entry.getKey(),
                                         entry.getValue()),
                          encodeValue(entry.getKey(),
                                      entry.getValue()))
                     .map((key, _, encodedValue) -> formatEntry(key, encodedValue));
    }

    private static Result<AetherKey> ensureRoundTrips(AetherKey key) {
        return success(key).filter(BackupError.KeyNotRoundTrippable.FACTORY.apply(printedKey(key.asString())),
                                   BackupEntryCodec::isRoundTrippable);
    }

    private static boolean isRoundTrippable(AetherKey key) {
        return parseCandidates(key.asString()).equals(List.of(key));
    }

    private static Result<AetherValue> ensureHeldType(AetherKey key, AetherValue value) {
        return success(value).filter(BackupError.ValueTypeRefused.FACTORY.apply(printedKey(key.asString()),
                                                                                value.getClass().getSimpleName()),
                                     candidate -> isHeldBy(key, candidate));
    }

    /// Whether `value` is the one value type `key`'s type holds. A key type without a binding holds nothing.
    private static boolean isHeldBy(AetherKey key, AetherValue value) {
        return option(VALUE_TYPES.get(key.getClass())).filter(type -> type == value.getClass())
                     .isPresent();
    }

    private Result<String> encodeValue(AetherKey key, AetherValue value) {
        return Result.lift(cause -> BackupError.ValueEncodingFailed.FACTORY.apply(printedKey(key.asString()),
                                                                                  Causes.fromThrowable(cause)),
                           () -> codec.encode(value))
                     .map(Base64.getEncoder()::encodeToString);
    }

    private static String formatEntry(AetherKey key, String encodedValue) {
        return encodedValue + SEPARATOR + escape(key.asString());
    }

    /// Header fields, then entries, then the checksum over both inserted as the last header line.
    private static Result<String> seal(BackupHeader header, List<String> entryLines) {
        var unsealed = Stream.concat(Stream.of(MAGIC + FORMAT_VERSION,
                                               LINEAGE + escape(header.lineageId()),
                                               INCARNATION + header.incarnation(),
                                               REVISION + header.revision(),
                                               INCARNATION_ID + escape(header.incarnationId()),
                                               ENTRIES + entryLines.size()),
                                     entryLines.stream())
                             .toList();

        return checksum(unsealed).map(sum -> joinLines(withChecksumLine(unsealed, sum)));
    }

    private static List<String> withChecksumLine(List<String> unsealed, String sum) {
        var lines = new ArrayList<>(unsealed);

        lines.add(CHECKSUM_LINE, CHECKSUM + sum);

        return lines;
    }

    private static String joinLines(List<String> lines) {
        return lines.stream()
                    .collect(Collectors.joining("\n", "", "\n"));
    }

    /// SHA-256, lowercase hex, over `lines` joined as a document is joined.
    static Result<String> checksum(List<String> lines) {
        return Result.lift(cause -> BackupError.ChecksumUnavailable.FACTORY.apply(Causes.fromThrowable(cause)),
                           () -> MessageDigest.getInstance("SHA-256"))
                     .map(digest -> HexFormat.of().formatHex(digest.digest(joinLines(lines).getBytes(StandardCharsets.UTF_8))));
    }

    // --- decode: document ---
    private Result<BackupDocument> decodeDocument(String document) {
        var lines = document.lines().toList();

        return parseHeader(lines).flatMap(parsed -> verifyChecksum(parsed, lines))
                          .flatMap(parsed -> decodeEntries(parsed, lines))
                          .flatMap(decoded -> ensureCanonical(document, decoded));
    }

    private static Result<ParsedHeader> verifyChecksum(ParsedHeader parsed, List<String> lines) {
        return checksum(withoutChecksumLine(lines)).flatMap(computed -> matchChecksum(parsed, computed));
    }

    private static List<String> withoutChecksumLine(List<String> lines) {
        return IntStream.range(0,
                               lines.size())
                        .filter(index -> index != CHECKSUM_LINE)
                        .mapToObj(lines::get)
                        .toList();
    }

    private static Result<ParsedHeader> matchChecksum(ParsedHeader parsed, String computed) {
        return parsed.checksum()
                     .equals(computed)
               ? success(parsed)
               : BackupError.ChecksumMismatch.FACTORY.apply(computed).result();
    }

    /// The decoded state must render back to exactly the document it came from.
    private Result<BackupDocument> ensureCanonical(String document, BackupDocument decoded) {
        return encode(decoded.header().revision(),
                      decoded.entries()).flatMap(rendered -> matchRendering(document, rendered, decoded));
    }

    private static Result<BackupDocument> matchRendering(String document, String rendered, BackupDocument decoded) {
        return document.equals(rendered)
               ? success(decoded)
               : BackupError.NonCanonicalDocument.FACTORY.apply(firstDifferingLine(document, rendered)).result();
    }

    private static int firstDifferingLine(String document, String rendered) {
        var left = document.split("\n", -1);
        var right = rendered.split("\n", -1);

        return IntStream.range(0,
                               Math.min(left.length, right.length))
                        .filter(index -> !left[index].equals(right[index]))
                        .findFirst()
                        .orElse(Math.min(left.length, right.length)) + 1;
    }

    // --- decode: header ---
    private static Result<ParsedHeader> parseHeader(List<String> lines) {
        return Result.all(headerField(lines, 0, MAGIC).flatMap(raw -> parseFormatVersion(raw, 1)),
                          headerField(lines, 1, LINEAGE).flatMap(raw -> parseLineage(raw, 2)),
                          headerField(lines, 2, INCARNATION).flatMap(raw -> parseLong(raw, 3, INCARNATION)),
                          headerField(lines, 3, REVISION).flatMap(raw -> parseLong(raw, 4, REVISION)),
                          headerField(lines, 4, INCARNATION_ID).flatMap(raw -> parseEscaped(raw, 5, INCARNATION_ID)),
                          headerField(lines, 5, ENTRIES).flatMap(raw -> parseEntryCount(raw, 6)),
                          headerField(lines, CHECKSUM_LINE, CHECKSUM))
                     .map((_, lineage, incarnation, revision, incarnationId, count, sum) -> ParsedHeader.parsedHeader(BackupHeader.backupHeader(lineage,
                                                                                                                                                incarnation,
                                                                                                                                                incarnationId,
                                                                                                                                                revision),
                                                                                                                      count,
                                                                                                                      sum));
    }

    /// The text after `prefix` on header line `index`, or a failure naming the field that is missing.
    private static Result<String> headerField(List<String> lines, int index, String prefix) {
        return option(index < lines.size()
                      ? lines.get(index)
                      : null).filter(line -> line.startsWith(prefix))
                     .map(line -> line.substring(prefix.length()))
                     .toResult(BackupError.MissingHeaderLine.FACTORY.apply(index + 1, prefix));
    }

    private static Result<Integer> parseFormatVersion(String raw, int lineNumber) {
        return Number.parseInt(raw)
                     .mapError(_ -> BackupError.MalformedHeaderValue.FACTORY.apply(lineNumber, MAGIC))
                     .filter(BackupError.UnsupportedFormatVersion.FACTORY, version -> version == FORMAT_VERSION);
    }

    private static Result<Long> parseLong(String raw, int lineNumber, String field) {
        return Number.parseLong(raw).mapError(_ -> BackupError.MalformedHeaderValue.FACTORY.apply(lineNumber, field));
    }

    private static Result<String> parseLineage(String raw, int lineNumber) {
        return parseEscaped(raw, lineNumber, LINEAGE);
    }

    private static Result<String> parseEscaped(String raw, int lineNumber, String field) {
        return unescape(raw).toResult(BackupError.MalformedHeaderValue.FACTORY.apply(lineNumber, field));
    }

    private static Result<Integer> parseEntryCount(String raw, int lineNumber) {
        return Number.parseInt(raw)
                     .mapError(_ -> BackupError.MalformedHeaderValue.FACTORY.apply(lineNumber, ENTRIES))
                     .filter(_ -> BackupError.MalformedHeaderValue.FACTORY.apply(lineNumber, ENTRIES),
                             Verify.Is::nonNegative);
    }

    // --- decode: entries ---
    private Result<BackupDocument> decodeEntries(ParsedHeader parsed, List<String> lines) {
        var entryLines = lines.subList(HEADER_LINES, lines.size());

        return ensureEntryCount(parsed.declaredEntries(),
                                entryLines.size()).flatMap(_ -> decodeEntryLines(entryLines))
                               .flatMap(BackupEntryCodec::toEntryMap)
                               .flatMap(entries -> ensureHeaderMatchesEntry(parsed.header(),
                                                                            entries))
                               .map(entries -> BackupDocument.backupDocument(parsed.header(),
                                                                             entries));
    }

    /// The header's lineage and incarnation must be exactly what the incarnation entry says — a document
    /// with two disagreeing incarnation sources is refused rather than ordered by the wrong one.
    private static Result<Map<AetherKey, AetherValue>> ensureHeaderMatchesEntry(BackupHeader header,
                                                                                Map<AetherKey, AetherValue> entries) {
        var expected = headerFor(header.revision(), entries);

        return expected.equals(header)
               ? success(entries)
               : BackupError.HeaderEntryMismatch.FACTORY.apply(header.lineageId()
                                                              + "@" + header.incarnation()
                                                              + "/" + header.incarnationId(),
                                                               expected.lineageId()
                                                              + "@" + expected.incarnation()
                                                              + "/" + expected.incarnationId())
                                                        .result();
    }

    private static Result<Unit> ensureEntryCount(int declared, int found) {
        return declared == found
               ? Result.unitResult()
               : BackupError.EntryCountMismatch.FACTORY.apply(declared, found).result();
    }

    /// Every entry line decoded, with all failures collected rather than the first.
    private Result<List<NumberedEntry>> decodeEntryLines(List<String> entryLines) {
        return Result.allOf(IntStream.range(0,
                                            entryLines.size())
                                     .mapToObj(index -> decodeEntry(HEADER_LINES + index + 1,
                                                                    entryLines.get(index)))
                                     .toList());
    }

    private Result<NumberedEntry> decodeEntry(int lineNumber, String line) {
        var separator = line.indexOf(SEPARATOR);

        if (separator <= 0) {
            return BackupError.MalformedEntry.FACTORY.apply(lineNumber, "no value and key columns").result();
        }

        return unescape(line.substring(separator + 1)).toResult(BackupError.MalformedEntry.FACTORY.apply(lineNumber,
                                                                                                         "invalid escape in the key"))
                       .flatMap(key -> decodeKeyAndValue(lineNumber,
                                                         key,
                                                         line.substring(0, separator)));
    }

    private Result<NumberedEntry> decodeKeyAndValue(int lineNumber, String key, String encodedValue) {
        return Result.all(decodeKey(lineNumber, key), decodeValue(lineNumber, key, encodedValue)).flatMap((decodedKey, value) -> ensureHeldType(lineNumber,
                                                                                                                                                decodedKey,
                                                                                                                                                value));
    }

    private static Result<NumberedEntry> ensureHeldType(int lineNumber, AetherKey key, AetherValue value) {
        return isHeldBy(key, value)
               ? success(NumberedEntry.numberedEntry(lineNumber, key, value))
               : BackupError.ValueTypeMismatch.FACTORY.apply(lineNumber,
                                                             namedKey(key.asString()),
                                                             value.getClass().getSimpleName())
                                                      .result();
    }

    private static Result<AetherKey> decodeKey(int lineNumber, String key) {
        return singleCandidate(lineNumber,
                               key,
                               parseCandidates(key)).filter(_ -> BackupError.NonCanonicalKey.FACTORY.apply(lineNumber,
                                                                                                           namedKey(key)),
                                                            parsed -> parsed.asString()
                                                                            .equals(key))
                              .filter(_ -> BackupError.KeyNotBackedUp.FACTORY.apply(lineNumber,
                                                                                    namedKey(key)),
                                      BackupEntryCodec::isBackedUp);
    }

    private static Result<AetherKey> singleCandidate(int lineNumber, String key, List<ClusterStateKey> candidates) {
        return switch (candidates.size()) {
            case 0 -> BackupError.UnrecognisedKey.FACTORY.apply(lineNumber).result();
            case 1 -> success(candidates.getFirst());
            default -> BackupError.AmbiguousKey.FACTORY.apply(lineNumber, namedKey(key)).result();
        };
    }

    private Result<AetherValue> decodeValue(int lineNumber, String key, String encodedValue) {
        return Text.decodeBase64(encodedValue)
                   .mapError(_ -> BackupError.General.VALUE_NOT_BASE64)
                   .flatMap(this::readValue)
                   .mapError(cause -> BackupError.ValueDecodingFailed.FACTORY.apply(lineNumber,
                                                                                    namedKey(key),
                                                                                    cause))
                   .filter(_ -> BackupError.ValueNotCanonical.FACTORY.apply(lineNumber,
                                                                            namedKey(key)),
                           this::isCanonical)
                   .map(EncodedValue::value);
    }

    private Result<EncodedValue> readValue(byte[] bytes) {
        return Result.lift(BackupEntryCodec::undecodable,
                           () -> codec.<Object> decode(bytes))
                     .flatMap(BackupEntryCodec::asAetherValue)
                     .map(value -> EncodedValue.encodedValue(value, bytes));
    }

    private static Cause undecodable(Throwable failure) {
        return BackupError.ValueUndecodable.FACTORY.apply(failure.getClass().getSimpleName());
    }

    /// The name of a key in a refusal of its line. A text that is no key, or that holds a separator, may be a piece of another
    /// entry, so it is not printed.
    private static String namedKey(String key) {
        return key.contains(SEPARATOR) || parseCandidates(key).isEmpty()
               ? "<unreadable>"
               : printedKey(key);
    }

    private static Result<AetherValue> asAetherValue(Object decoded) {
        return decoded instanceof AetherValue value
               ? success(value)
               : BackupError.NotAKvValue.FACTORY.apply(decoded.getClass().getName()).result();
    }

    /// Re-encoding must reproduce the stored bytes exactly; anything else means the document was not
    /// written by this codec from this value — including bytes past the end of the value. A value
    /// that cannot be re-encoded at all is, by the same test, not canonical.
    private boolean isCanonical(EncodedValue encoded) {
        return Arrays.equals(Result.lift(() -> codec.encode(encoded.value())).or(new byte[0]),
                             encoded.bytes());
    }

    /// Every repeated key is reported at the line that repeats it.
    private static Result<Map<AetherKey, AetherValue>> toEntryMap(List<NumberedEntry> entries) {
        var map = new HashMap<AetherKey, AetherValue>();
        var checked = new ArrayList<Result<NumberedEntry>>();

        for (var entry : entries) {
            checked.add(map.putIfAbsent(entry.key(), entry.value()) == null
                        ? success(entry)
                        : BackupError.DuplicateKey.FACTORY.apply(entry.lineNumber(),
                                                                 namedKey(entry.key().asString()))
                                                          .result());
        }

        return Result.allOf(checked).map(_ -> Map.copyOf(map));
    }

    // --- keys ---
    /// The key is read as `Object`: a node's KV store also holds foreign-typed atoms under its
    /// `AetherKey` parameter (`LeaderKey`), and a typed read would throw on them. They are not backed up.
    private static boolean isBackedUpEntry(Map.Entry<AetherKey, AetherValue> entry) {
        Object key = entry.getKey();

        return key instanceof ClusterStateKey clusterState && clusterState.isBackedUp();
    }

    private static String keyString(Map.Entry<AetherKey, AetherValue> entry) {
        return entry.getKey()
                    .asString();
    }

    /// Every backed-up key type that accepts `key`. Exactly one for a well-formed document; a parser that
    /// throws on hostile input counts as not accepting it.
    static List<ClusterStateKey> parseCandidates(String key) {
        return BINDINGS.stream()
                       .flatMap(binding -> tryParse(binding.parser(),
                                                    key).stream())
                       .toList();
    }

    private static Option<ClusterStateKey> tryParse(Fn1<Result<? extends ClusterStateKey>, String> parser, String key) {
        return Result.lift(() -> parser.apply(key))
                     .flatMap(parsed -> parsed.map(ClusterStateKey.class::cast))
                     .option();
    }

    // --- escaping ---
    static String escape(String text) {
        return text.replace("\\", "\\\\")
                   .replace("\n", "\\n")
                   .replace("\r", "\\r");
    }

    /// Inverse of [#escape]; absent when `text` holds an escape [#escape] never produces.
    static Option<String> unescape(String text) {
        var out = new StringBuilder(text.length());
        var index = 0;

        while (index < text.length()) {
            var current = text.charAt(index++);

            if (current != '\\') {
                out.append(current);
                continue;
            }

            if (index == text.length()) {
                return none();
            }

            switch (text.charAt(index++)) {
                case '\\' -> out.append('\\');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                default -> {
                    return none();
                }
            }
        }

        return some(out.toString());
    }
}
