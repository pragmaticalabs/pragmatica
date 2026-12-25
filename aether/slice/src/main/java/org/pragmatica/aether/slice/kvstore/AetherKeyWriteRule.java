// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

import org.pragmatica.aether.slice.kvstore.AetherKey.*;
import org.pragmatica.aether.slice.kvstore.AetherValue.*;
import org.pragmatica.cluster.state.kvstore.*;
import org.pragmatica.lang.Option;


/// Who may overwrite each [AetherKey] type: the value types it holds, and the rule the store applies to a second put.
///
/// The only facts declared here are the key to value pairs, plus a reason wherever nothing fences the key. The fences
/// are read from the markers of the key and value types, as `KVStore` reads them. The switch has no default, so a new
/// key type does not compile until it has an arm.
///
/// The store enforces the pair on a put: every [AetherKey] is a [ValueTypedKey], so a value of a type this table does
/// not name for it is refused. Only the incoming value is judged. A snapshot installed from another replica and replicated
/// effects are stored as they come, not checked. Removal rules are not described.
public record AetherKeyWriteRule(List<Class<? extends AetherValue>> valueTypes,
                                 Set<Fence> fences,
                                 Option<String> lastWriterWinsReason) {
    /// One way the store judges a put. An empty set means last writer wins.
    public enum Fence {
        WRITE_ONCE(marked(WriteOnceKey.class)),
        FENCED_WRITE_ONLY(marked(FencedWriteOnly.class)),
        LEADER_ONLY(marked(LeaderAuthorizedKey.class).or(marked(RetiredWithUnit.class))
                          .or(marked(LeaderAuthorized.class))),
        ASSIGNMENT(marked(AssignmentGuarded.class)),
        PRESENCE(marked(PresenceGuarded.class)),
        BOUND_HOLDER(marked(HolderGuarded.class).and(marked(HolderBound.class))),
        HOLDER_CLAIM(marked(HolderFenced.class)),
        OWNER(marked(OwnerFenced.class)),
        VERSION(marked(VersionFenced.class)),
        MONOTONIC(marked(MonotonicFenced.class)),
        INCARNATION(marked(IncarnationFenced.class)),
        COMMUNITY(marked(CommunityFenced.class)),
        TRANSITION(marked(TransitionFenced.class)),
        EPOCH(marked(EpochBearing.class)),
        SCOPE(marked(ScopedMonotonic.class)),
        /// Not a refusal: concurrent writes fold into one value.
        MERGE(marked(GrowOnlyMergeable.class));
        private final BiPredicate<Class<?>, Class<?>> judges;
        Fence(BiPredicate<Class<?>, Class<?>> judges) {
            this.judges = judges;
        }
        /// Whether the store applies this fence to a put of `valueType` under a key of `keyType`.
        public boolean judges(Class<?> keyType, Class<?> valueType) {
            return judges.test(keyType, valueType);
        }
        /// Whether the key type or the value type carries `marker`.
        private static BiPredicate<Class<?>, Class<?>> marked(Class<?> marker) {
            return (keyType, valueType) -> marker.isAssignableFrom(keyType) || marker.isAssignableFrom(valueType);
        }
    }

    private static final Map<Class<?>, Class<?>> DECLARED_VALUE_TYPES = new ConcurrentHashMap<>();

    /// The first value type of `key`'s rule, remembered per key type: it is read on every put.
    static Class<?> declaredValueType(AetherKey key) {
        return DECLARED_VALUE_TYPES.computeIfAbsent(key.getClass(),
                                                    _ -> writeRuleOf(key).valueTypes()
                                                                    .getFirst());
    }

    /// The rule of `key`'s type.
    public static AetherKeyWriteRule writeRuleOf(AetherKey key) {
        return switch (key) {
            case SliceTargetKey _ -> lastWriterWins(key,
                                                    "the target is intent: the latest operator or deployment decision stands",
                                                    SliceTargetValue.class);
            case ArtifactVersionsKey _ -> fenced(key, ArtifactVersionsValue.class);
            case ArtifactContentKey _ -> fenced(key, ArtifactContentValue.class);
            case GlobalGcSweepKey _ -> fenced(key, GlobalGcSweepValue.class);
            case GlobalDeleteLogKey _ -> fenced(key, GlobalDeleteLogValue.class);
            case EncryptionMarkerKey _ -> fenced(key, EncryptionMarkerValue.class);
            case EncryptionMarkerCoveredKey _ -> lastWriterWins(key,
                                                                "a constant marker: every write carries the same value",
                                                                EncryptionMarkerCoveredValue.class);
            case ArtifactPointerKey _ -> fenced(key, ArtifactPointerValue.class);
            case AppBlueprintKey _ -> lastWriterWins(key,
                                                     "the latest publish or rollback of a blueprint is its definition",
                                                     AppBlueprintValue.class);
            case DeploymentOutcomeKey _ -> fenced(key, DeploymentOutcomeValue.class);
            case SliceNodeKey _ -> lastWriterWins(key,
                                                  "state report of one slice instance: the newest supersedes",
                                                  SliceNodeValue.class);
            case EndpointKey _ -> lastWriterWins(key,
                                                 "registration of one endpoint instance: the newest supersedes",
                                                 EndpointValue.class);
            case VersionRoutingKey _ -> lastWriterWins(key,
                                                       "the current traffic split of an artifact",
                                                       VersionRoutingValue.class);
            case DeploymentKey _ -> lastWriterWins(key, "the latest state of one deployment", DeploymentValue.class);
            case PreviousVersionKey _ -> lastWriterWins(key,
                                                        "rollback bookkeeping: only the latest version pair is read",
                                                        PreviousVersionValue.class);
            case HttpNodeRouteKey _ -> lastWriterWins(key, "one node publishes its own route", HttpNodeRouteValue.class);
            case LogLevelKey _ -> lastWriterWins(key, "operator setting: the latest one applies", LogLevelValue.class);
            case ObservabilityConfigKey _ -> lastWriterWins(key,
                                                            "operator setting: the latest one applies",
                                                            ObservabilityConfigValue.class);
            case AlertThresholdKey _ -> lastWriterWins(key,
                                                       "operator setting: the latest one applies",
                                                       AlertThresholdValue.class);
            case TopicSubscriptionKey _ -> lastWriterWins(key,
                                                          "one node re-publishes its own subscription",
                                                          TopicSubscriptionValue.class);
            case TopicPublisherKey _ -> lastWriterWins(key,
                                                       "one node re-publishes its own publisher entry",
                                                       TopicPublisherValue.class);
            case ScheduledTaskKey _ -> lastWriterWins(key,
                                                      "registration of a scheduled task, re-published on activation",
                                                      ScheduledTaskValue.class);
            case ScheduledTaskPauseKey _ -> lastWriterWins(key,
                                                           "operator pause marker: the latest one applies",
                                                           ScheduledTaskPauseValue.class);
            case ScheduledTaskStateKey _ -> fenced(key, ScheduledTaskStateValue.class);
            case ScheduledTaskClaimKey _ -> fenced(key, ScheduledTaskClaimValue.class);
            case DrainLedgerKey _ -> fenced(key, DrainLedger.class);
            case AdmissionEpochKey _ -> fenced(key, AdmissionEpochValue.class);
            case BackupRemoteKey _ -> fenced(key, BackupRemoteValue.class);
            case ConfigKey _ -> lastWriterWins(key, "operator setting: the latest one applies", ConfigValue.class);
            case ActivationDirectiveKey _ -> fenced(key, ActivationDirectiveValue.class);
            case SchemaVersionKey _ -> lastWriterWins(key,
                                                      "a publish arms the record together with its blueprint; every other writer replaces only the record it read",
                                                      SchemaVersionValue.class);
            case SchemaMigrationLockKey _ -> fenced(key, SchemaMigrationLockValue.class);
            case GossipKeyRotationKey _ -> fenced(key, GossipKeyRotationValue.class);
            case GovernorAnnouncementKey _ -> fenced(key, GovernorAnnouncementValue.class);
            case CapacityLedgerKey _ -> fenced(key, CapacityLedgerValue.class);
            case CapacityReservationKey _ -> fenced(key, CapacityReservationValue.class);
            case CapacityAdmissionKey _ -> fenced(key, CapacityAdmissionValue.class);
            case NodeReplacementKey _ -> fenced(key, NodeReplacementValue.class);
            case UnconfirmedTerminationKey _ -> fenced(key, UnconfirmedTerminationValue.class);
            case FsmWarningKey _ -> fenced(key, FsmWarningValue.class);
            case UpgradeRunKey _ -> fenced(key, UpgradeRunValue.class);
            case WorkflowRunKey _ -> fenced(key, WorkflowRunValue.class);
            case WorkflowClaimKey _ -> fenced(key, WorkflowClaimValue.class);
            case CommunityPlacementAvailabilityKey _ -> fenced(key, CommunityPlacementAvailabilityValue.class);
            case CommunityPlacementOperationKey _ -> fenced(key, CommunityPlacementOperationValue.class);
            case NodePlacementKey _ -> lastWriterWins(key,
                                                      "latest placement of one node; no store-side fence",
                                                      NodePlacementValue.class);
            case CommunityKey _ -> lastWriterWins(key,
                                                  "latest description of a community; no store-side fence",
                                                  CommunityValue.class);
            case NodeArtifactKey _ -> lastWriterWins(key,
                                                     "state report about one node and artifact: the newest supersedes",
                                                     NodeArtifactValue.class);
            case NodeRoutesKey _ -> lastWriterWins(key, "one node publishes its own routes", NodeRoutesValue.class);
            case SliceDesiredKey _ -> fenced(key, SliceDesiredValue.class);
            case SliceObservedKey _ -> fenced(key, SliceObservedValue.class);
            case DeploymentApplyKey _ -> lastWriterWins(key,
                                                        "record of the newest apply of an application",
                                                        DeploymentApplyValue.class);
            case ArtifactJudgmentKey _ -> fenced(key, ArtifactJudgmentValue.class);
            case DeclaredRouteKey _ -> fenced(key, DeclaredRouteValue.class);
            case NodeDepartureKey _ -> fenced(key, NodeDepartureValue.class);
            case DirectiveReceiptKey _ -> fenced(key, DirectiveReceiptValue.class);
            case NodeIdentityKey _ -> fenced(key, NodeLifecycleValue.class);
            case ConsumerAssignmentKey _ -> fenced(key, ConsumerAssignmentValue.class);
            case StreamCursorCheckpointKey _ -> fenced(key, StreamCursorCheckpointValue.class);
            case StreamRegistrationKey _ -> lastWriterWins(key,
                                                           "one node re-publishes its own registration",
                                                           StreamRegistrationValue.class);
            case EntityKeyspaceRegistrationKey _ -> lastWriterWins(key,
                                                                   "one node re-publishes its own registration",
                                                                   EntityKeyspaceRegistrationValue.class);
            case StorageStatusKey _ -> lastWriterWins(key,
                                                      "one node reports its own storage status",
                                                      StorageStatusValue.class);
            case ClusterConfigKey _ -> fenced(key, ClusterConfigValue.class);
            case StreamConfigKey _ -> fenced(key, StreamConfigValue.class);
            case ApiKeyKey _ -> fenced(key, ApiKeyValue.class);
            case ApiKeyAuditKey _ -> lastWriterWins(key,
                                                    "each audit entry is written under its own id",
                                                    ApiKeyAuditValue.class);
            case DhtPartitionOwnershipKey _ -> fenced(key, DhtPartitionOwnershipValue.class);
            case StreamPartitionOwnershipKey _ -> fenced(key, StreamPartitionOwnershipValue.class);
            case NodeLeaseKey _ -> lastWriterWins(key,
                                                  "one node renews its own lease; its holder guard is inert, the value binds no holder",
                                                  NodeLeaseValue.class);
            case NodeRecordKey _ -> fenced(key, NodeRecordValue.class);
            case RingStateKey _ -> fenced(key, RingStateValue.class);
            case QuorumHeartbeatKey _ -> lastWriterWins(key, "a heartbeat: the newest wins", QuorumHeartbeatValue.class);
            case SpokesmanKey _ -> lastWriterWins(key, "one node writes its own row", SpokesmanValue.class);
            case StreamPartitionRecoveryKey _ -> fenced(key, StreamPartitionRecoveryValue.class);
            case ProvisioningSlotKey _ -> lastWriterWins(key,
                                                         "latest state of a provisioning slot; no store-side fence",
                                                         ProvisioningSlotValue.class);
            case AutoHealStateKey _ -> lastWriterWins(key,
                                                      "the latest auto-heal setting applies",
                                                      AutoHealStateValue.class);
            case NodeIdHighWaterKey _ -> fenced(key, NodeIdHighWaterValue.class);
            case ClusterIncarnationKey _ -> fenced(key, ClusterIncarnationValue.class);
            case DeploymentEngineKey _ -> fenced(key, DeploymentEngineValue.class);
            case DhtReplicationChangeKey _ -> fenced(key, DhtReplicationChangeValue.class);
            case DhtReplicationReportKey _ -> lastWriterWins(key,
                                                             "latest report of one node",
                                                             DhtReplicationReportValue.class);
            case BackupRestoreKey _ -> fenced(key, BackupRestoreValue.class);
            case ConsumerGroupKey _ -> fenced(key, ConsumerGroupValue.class, ConsumerGroupTombstone.class);
            case StreamRegistryKey _ -> lastWriterWins(key, "latest registry row of a stream", StreamRegistryValue.class);
            case StreamRegistryHolderKey _ -> fenced(key, StreamRegistryHolderValue.class);
            case BlueprintStreamBindingsKey _ -> lastWriterWins(key,
                                                                "bindings of a blueprint, rewritten on publish",
                                                                BlueprintStreamBindingsValue.class);
            case EntityCheckpointKey _ -> fenced(key, EntityFoldCheckpointValue.class);
            case EntitySeedOfferKey _ -> lastWriterWins(key, "the latest offer supersedes", EntitySeedOfferValue.class);
            case EntityArcWaiverKey _ -> fenced(key, EntityArcWaiverValue.class);
            case AetherKey.Streams.StreamNameIndexKey _ -> fenced(key, AetherValue.Streams.StreamNameIndexValue.class);
            case AetherKey.Streams.StreamDefKey _ -> fenced(key, AetherValue.Streams.StreamDefValue.class);
            case AetherKey.Streams.PartitionMetaKey _ -> fenced(key, AetherValue.Streams.PartitionMetaValue.class);
            case AetherKey.Streams.LandingMarkKey _ -> fenced(key, AetherValue.Streams.LandingMarkValue.class);
            case AetherKey.Streams.DeclaredLossKey _ -> fenced(key, AetherValue.Streams.DeclaredLossValue.class);
            case AetherKey.Streams.CursorKey _ -> fenced(key, AetherValue.Streams.CursorValue.class);
            case AetherKey.Streams.ConsumerGroupKey _ -> fenced(key, AetherValue.Streams.ConsumerGroupValue.class);
            case AetherKey.Streams.EntityCheckpointKey _ -> fenced(key, AetherValue.Streams.EntityCheckpointValue.class);
            case AetherKey.Streams.StreamHolderKey _ -> fenced(key, AetherValue.Streams.StreamHolderValue.class);
        };
    }

    @SafeVarargs
    private static AetherKeyWriteRule fenced(AetherKey key, Class<? extends AetherValue>... valueTypes) {
        return rule(key, Option.none(), Arrays.asList(valueTypes));
    }

    @SafeVarargs
    private static AetherKeyWriteRule lastWriterWins(AetherKey key,
                                                     String reason,
                                                     Class<? extends AetherValue>... valueTypes) {
        return rule(key, Option.some(reason), Arrays.asList(valueTypes));
    }

    private static AetherKeyWriteRule rule(AetherKey key,
                                           Option<String> reason,
                                           List<Class<? extends AetherValue>> valueTypes) {
        return new AetherKeyWriteRule(List.copyOf(valueTypes), fencesOf(key.getClass(), valueTypes), reason);
    }

    private static Set<Fence> fencesOf(Class<?> keyType, List<Class<? extends AetherValue>> valueTypes) {
        var fences = EnumSet.noneOf(Fence.class);

        for (var fence : Fence.values()) {
            if (valueTypes.stream().anyMatch(valueType -> fence.judges(keyType, valueType))) {
                fences.add(fence);
            }
        }

        return Collections.unmodifiableSet(fences);
    }
}
