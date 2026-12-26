// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.config.SharedTierConfig;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// What the leader has to write so that the stream catalog says what the committed stream configurations say. Computed from one read of the rows
/// and from nothing else: a change missed during a leader change is found the same way as one just announced.
///
/// @param steps       writes a present configuration asks for, and the removal of what an ended stream leaves behind
/// @param retirements writes for names whose configuration is absent. Absent here can also mean "not applied here yet", so they may be
///                    submitted only from a read made after every committed row was applied
/// @param alarms      configurations that get no entry, or whose change is refused
record StreamCatalogPlan(List<Step> steps, List<Step> retirements, Set<OperatorWarning> alarms) {
    private static final StreamCatalogPlan NOTHING = streamCatalogPlan(List.of(), List.of(), Set.of());

    static StreamCatalogPlan streamCatalogPlan(List<Step> steps, List<Step> retirements, Set<OperatorWarning> alarms) {
        return new StreamCatalogPlan(List.copyOf(steps), List.copyOf(retirements), Set.copyOf(alarms));
    }

    /// One all-or-nothing write. Every row it was derived from is expected unchanged: as a guard, or as the expected value of a mutation.
    ///
    /// @param event what to report once this write is accepted
    record Step(AetherKey key,
                List<ReadWitness<AetherKey>> guards,
                List<Mutation<AetherKey, AetherValue>> mutations,
                Option<OperatorWarning> event) {
        static Step step(AetherKey key,
                         List<ReadWitness<AetherKey>> guards,
                         List<Mutation<AetherKey, AetherValue>> mutations,
                         Option<OperatorWarning> event) {
            return new Step(key, List.copyOf(guards), List.copyOf(mutations), event);
        }
    }

    private record Configured(String name, StreamConfigValue row) {
        static Configured configured(String name, StreamConfigValue row) {
            return new Configured(name, row);
        }

        static Stream<Configured> configured(AetherKey key, AetherValue value) {
            return key instanceof StreamConfigKey configKey && value instanceof StreamConfigValue row
                   ? Stream.of(configured(configKey.streamName(), row))
                   : Stream.empty();
        }

        long incarnation() {
            return row.config()
                      .incarnation();
        }

        boolean hasIncarnation() {
            return incarnation() != StreamConfig.NO_INCARNATION;
        }
    }

    /// The catalog entry of one address as read: the uid its name row names and the definition under that uid.
    ///
    /// @param configurations every configuration name that means the address, present or absent. Which name has the entry, and whether one has it
    ///                       at all, is derived from all of them, so every step on the entry expects all of them unchanged
    private record Entry(StreamAddress address,
                         Option<StreamUid> uid,
                         Option<StreamDefValue> definition,
                         List<ReadWitness<AetherKey>> configurations) {
        static Entry entry(Map<AetherKey, AetherValue> rows, StreamAddress address) {
            var uid = StreamCatalog.namedUid(rows, address);

            return new Entry(address,
                             uid,
                             uid.flatMap(named -> StreamCatalog.definition(rows, named)),
                             StreamCatalog.configNames(address)
                                          .stream()
                                          .map(name -> configurationWitness(rows, name))
                                          .toList());
        }

        private static ReadWitness<AetherKey> configurationWitness(Map<AetherKey, AetherValue> rows, String name) {
            var key = StreamConfigKey.streamConfigKey(name);

            return new ReadWitness<>(key,
                                     option(rows.get(key)).map(Object.class::cast));
        }

        Option<StreamDefValue> active() {
            return definition.filter(value -> value.state() == StreamLifecycleState.ACTIVE);
        }

        boolean isUnreadable() {
            return definition.filter(value -> value.state() == StreamLifecycleState.UNKNOWN)
                             .isPresent();
        }

        /// The definition row as read, for a step that does not change it.
        List<ReadWitness<AetherKey>> definitionWitness() {
            return uid.map(this::witnessUnder)
                      .stream()
                      .toList();
        }

        private ReadWitness<AetherKey> witnessUnder(StreamUid named) {
            return new ReadWitness<>(StreamDefKey.streamDefKey(named), definition.map(Object.class::cast));
        }

        ReadWitness<AetherKey> nameWitness() {
            return new ReadWitness<>(StreamNameIndexKey.streamNameIndexKey(address), nameRow().map(Object.class::cast));
        }

        Mutation<AetherKey, AetherValue> nameMutation(Option<StreamUid> replacement) {
            return new Mutation<>(StreamNameIndexKey.streamNameIndexKey(address),
                                  nameRow(),
                                  replacement.map(StreamNameIndexValue::streamNameIndexValue));
        }

        private Option<AetherValue> nameRow() {
            return uid.map(StreamNameIndexValue::streamNameIndexValue);
        }

        /// The end of an active definition, none when there is no active one to end.
        List<Mutation<AetherKey, AetherValue>> tombstone() {
            return active().map(StreamCatalog::tombstoned)
                         .map(this::definitionMutation)
                         .or(List.of());
        }

        List<Mutation<AetherKey, AetherValue>> definitionMutation(StreamDefValue replacement) {
            return uid.<Mutation<AetherKey, AetherValue>> map(named -> new Mutation<>(StreamDefKey.streamDefKey(named),
                                                                                      definition.map(AetherValue.class::cast),
                                                                                      some(replacement)))
                      .stream()
                      .toList();
        }
    }

    /// `mint` gives the uid of a new stream; a uid of a plan that is not submitted, or is refused, is never used.
    static StreamCatalogPlan streamCatalogPlan(Map<AetherKey, AetherValue> rows, Supplier<StreamUid> mint) {
        var configured = rows.entrySet()
                             .stream()
                             .flatMap(row -> Configured.configured(row.getKey(),
                                                                   row.getValue()))
                             .sorted(Comparator.comparing(Configured::name))
                             .toList();
        var byAddress = configured.stream()
                                  .flatMap(StreamCatalogPlan::addressed)
                                  .collect(Collectors.groupingBy(Addressed::address,
                                                                 Collectors.mapping(Addressed::configured,
                                                                                    Collectors.toList())));

        return Stream.of(configured.stream().map(StreamCatalogPlan::refusedConfiguration),
                         byAddress.entrySet()
                                  .stream()
                                  .map(named -> entryPlan(Entry.entry(rows,
                                                                      named.getKey()),
                                                          named.getValue(),
                                                          mint)),
                         unconfigured(rows,
                                      byAddress.keySet()).map(StreamCatalogPlan::retirement),
                         lossRecordsOfEndedStreams(rows).map(StreamCatalogPlan::stepOnly))
                     .flatMap(plans -> plans)
                     .reduce(NOTHING, StreamCatalogPlan::and);
    }

    private record Addressed(StreamAddress address, Configured configured) {
        static Addressed addressed(StreamAddress address, Configured configured) {
            return new Addressed(address, configured);
        }
    }

    /// A configuration without an incarnation is kept here: it gets no entry, but its name is configured, so an entry of the name is not retired.
    private static Stream<Addressed> addressed(Configured configured) {
        return StreamCatalog.streamAddress(configured.name())
                            .map(address -> Addressed.addressed(address, configured))
                            .stream();
    }

    private StreamCatalogPlan and(StreamCatalogPlan other) {
        return streamCatalogPlan(joined(steps, other.steps),
                                 joined(retirements, other.retirements),
                                 joined(alarms, other.alarms));
    }

    private static List<Step> joined(List<Step> first, List<Step> second) {
        return Stream.concat(first.stream(),
                             second.stream())
                     .toList();
    }

    private static Set<OperatorWarning> joined(Set<OperatorWarning> first, Set<OperatorWarning> second) {
        var all = new HashSet<>(first);

        all.addAll(second);

        return all;
    }

    private static StreamCatalogPlan stepOnly(Step step) {
        return streamCatalogPlan(List.of(step), List.of(), Set.of());
    }

    private static StreamCatalogPlan alarmOnly(OperatorWarningCode code, String subject, String message) {
        return streamCatalogPlan(List.of(),
                                 List.of(),
                                 Set.of(OperatorWarning.operatorWarning(code, subject, message)));
    }

    private static StreamCatalogPlan refusedConfiguration(Configured configured) {
        return StreamCatalog.streamAddress(configured.name()).fold(cause -> withoutAddress(configured, cause),
                                                                   _ -> withoutIncarnation(configured));
    }

    private static StreamCatalogPlan withoutAddress(Configured configured, Cause cause) {
        return entryRefused(configured.name(), "its name is no stream address: " + cause.message());
    }

    private static StreamCatalogPlan withoutIncarnation(Configured configured) {
        return configured.hasIncarnation()
               ? NOTHING
               : entryRefused(configured.name(), "its stored configuration carries no incarnation");
    }

    private static StreamCatalogPlan entryRefused(String configName, String reason) {
        return alarmOnly(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED,
                         configName,
                         "Stream '" + configName + "' gets no stream catalog entry: " + reason);
    }

    private static StreamCatalogPlan entryPlan(Entry entry, List<Configured> sameAddress, Supplier<StreamUid> mint) {
        return Option.from(sameAddress.stream().filter(Configured::hasIncarnation).min(precedence(entry)))
                     .map(chosen -> leftOut(chosen, sameAddress).and(entryPlan(entry, chosen, mint)))
                     .or(NOTHING);
    }

    /// Two configuration names can mean one address. The one the active definition was written for keeps it, so a second name never ends a stream;
    /// without such a one the full name is taken.
    private static Comparator<Configured> precedence(Entry entry) {
        var names = StreamCatalog.configNames(entry.address());

        return Comparator.<Configured, Boolean> comparing(configured -> !isDefinedBy(entry, configured)).thenComparing(configured -> names.indexOf(configured.name()));
    }

    private static boolean isDefinedBy(Entry entry, Configured configured) {
        return entry.active()
                    .filter(definition -> definition.incarnation() == configured.incarnation())
                    .isPresent();
    }

    private static StreamCatalogPlan leftOut(Configured chosen, List<Configured> sameAddress) {
        return sameAddress.stream()
                          .filter(Configured::hasIncarnation)
                          .filter(configured -> !configured.equals(chosen))
                          .map(configured -> entryRefused(configured.name(),
                                                          "it means the same stream address as '" + chosen.name()
                                                         + "', which has the entry"))
                          .reduce(NOTHING, StreamCatalogPlan::and);
    }

    private static StreamCatalogPlan entryPlan(Entry entry, Configured configured, Supplier<StreamUid> mint) {
        if (entry.isUnreadable()) {
            return entryRefused(configured.name(), "the state of its stored definition is not known to this version");
        }

        return entry.active()
                    .fold(() -> newStream(entry, configured, mint),
                          active -> existingStream(entry, configured, active));
    }

    private static StreamCatalogPlan newStream(Entry entry, Configured configured, Supplier<StreamUid> mint) {
        var definition = desired(entry,
                                 configured,
                                 configured.row().createdAt());

        return definition.admitsFrom(none())
               ? stepOnly(newStream(entry, definition, mint.get()))
               : entryRefused(configured.name(),
                              "its partition count, replication factor or confirmation factor is not positive");
    }

    private static Step newStream(Entry entry, StreamDefValue definition, StreamUid uid) {
        var guards = Stream.concat(entry.configurations().stream(),
                                   entry.definitionWitness().stream()).toList();

        return Step.step(StreamNameIndexKey.streamNameIndexKey(entry.address()),
                         guards,
                         List.of(new Mutation<>(StreamDefKey.streamDefKey(uid), none(), some(definition)),
                                 entry.nameMutation(some(uid))),
                         none());
    }

    private static StreamCatalogPlan existingStream(Entry entry, Configured configured, StreamDefValue active) {
        return active.incarnation() == configured.incarnation()
               ? sameStream(entry, configured, active, desired(entry, configured, active.createdAtMs()))
               : stepOnly(earlierStream(entry));
    }

    /// The name belongs to another stream now. The new one gets its uid in a later step, from rows read after this one.
    private static Step earlierStream(Entry entry) {
        return ending(entry, none());
    }

    private static StreamCatalogPlan sameStream(Entry entry,
                                                Configured configured,
                                                StreamDefValue active,
                                                StreamDefValue desired) {
        if (desired.equals(active)) {
            return NOTHING;
        }

        return desired.admitsFrom(some(active))
               ? stepOnly(Step.step(StreamNameIndexKey.streamNameIndexKey(entry.address()),
                                    Stream.concat(entry.configurations().stream(),
                                                  Stream.of(entry.nameWitness()))
                                          .toList(),
                                    entry.definitionMutation(desired),
                                    none()))
               : alarmOnly(OperatorWarningCode.STREAM_SETTINGS_CHANGE_REFUSED,
                           configured.name(),
                           "The stream catalog keeps the earlier settings of stream '" + configured.name()
                          + "': its committed configuration lowers the replication or confirmation factor, or changes a setting that is fixed "
                          + "for the life of a stream");
    }

    private static StreamDefValue desired(Entry entry, Configured configured, long createdAtMs) {
        return StreamCatalog.activeDefinition(entry.address(),
                                              configured.row().config(),
                                              SharedTierConfig.STREAMS_INSTANCE,
                                              createdAtMs);
    }

    private static Stream<Entry> unconfigured(Map<AetherKey, AetherValue> rows, Set<StreamAddress> configured) {
        return rows.keySet()
                   .stream()
                   .filter(StreamNameIndexKey.class::isInstance)
                   .map(StreamNameIndexKey.class::cast)
                   .map(StreamNameIndexKey::address)
                   .filter(address -> !configured.contains(address))
                   .sorted(Comparator.comparing(StreamAddress::asString))
                   .map(address -> Entry.entry(rows, address))
                   .filter(entry -> !entry.isUnreadable());
    }

    /// Guarded by the absence of every configuration name that means the address, so a stream created meanwhile keeps its entry.
    private static StreamCatalogPlan retirement(Entry entry) {
        return streamCatalogPlan(List.of(),
                                 List.of(ending(entry,
                                                entry.active().map(_ -> retired(entry.address())))),
                                 Set.of());
    }

    /// One step per ended stream that still has records of declared losses. The end of a stream is final, so nothing has to be waited for; the step
    /// expects the ended definition unchanged. It follows the end in a pass of its own, and so also takes a record committed next to the end.
    /// A record committed after the last pass stays until the next leader change or stream configuration put or removal, as only those events run
    /// this removal again.
    private static Stream<Step> lossRecordsOfEndedStreams(Map<AetherKey, AetherValue> rows) {
        return rows.keySet()
                   .stream()
                   .filter(DeclaredLossKey.class::isInstance)
                   .map(DeclaredLossKey.class::cast)
                   .collect(Collectors.groupingBy(DeclaredLossKey::uid))
                   .entrySet()
                   .stream()
                   .flatMap(byStream -> lossRecordsRemoval(rows,
                                                           byStream.getKey(),
                                                           byStream.getValue()).stream());
    }

    private static Option<Step> lossRecordsRemoval(Map<AetherKey, AetherValue> rows,
                                                   StreamUid uid,
                                                   List<DeclaredLossKey> records) {
        return StreamCatalog.definition(rows, uid)
                            .filter(definition -> definition.state() == StreamLifecycleState.TOMBSTONED)
                            .map(definition -> lossRecordsRemoval(rows,
                                                                  new ReadWitness<>(StreamDefKey.streamDefKey(uid),
                                                                                    some(definition)),
                                                                  records));
    }

    private static Step lossRecordsRemoval(Map<AetherKey, AetherValue> rows,
                                           ReadWitness<AetherKey> ended,
                                           List<DeclaredLossKey> records) {
        return Step.step(ended.key(),
                         List.of(ended),
                         records.stream().map(lossRecord -> removal(rows, lossRecord)).toList(),
                         none());
    }

    private static Mutation<AetherKey, AetherValue> removal(Map<AetherKey, AetherValue> rows, AetherKey key) {
        return new Mutation<>(key, option(rows.get(key)), none());
    }

    /// What closes the alarms of an earlier plan that this one does not have. An alarm that only gives another reason now is not closed.
    Set<OperatorWarning> recoveriesOf(Set<OperatorWarning> earlier) {
        return earlier.stream()
                      .filter(this::isOver)
                      .map(StreamCatalogPlan::recovery)
                      .collect(Collectors.toSet());
    }

    private boolean isOver(OperatorWarning earlier) {
        return alarms.stream()
                     .noneMatch(alarm -> alarm.code() == earlier.code() && alarm.subject()
                                                                                .equals(earlier.subject()));
    }

    private static OperatorWarning recovery(OperatorWarning alarm) {
        return alarm.code() == OperatorWarningCode.STREAM_SETTINGS_CHANGE_REFUSED
               ? OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_SETTINGS_CHANGE_SETTLED,
                                                 alarm.subject(),
                                                 "The committed configuration of stream '" + alarm.subject()
                                                + "' asks for no refused change any more, or is gone")
               : OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CATALOG_ENTRY_ACCEPTED,
                                                 alarm.subject(),
                                                 "Nothing refuses a stream catalog entry to '" + alarm.subject()
                                                + "' any more: its configuration was changed or is gone");
    }

    private static OperatorWarning retired(StreamAddress address) {
        return OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_DEFINITION_RETIRED,
                                               address.asString(),
                                               "The definition of stream '" + address.asString()
                                              + "' is retired: the stream has no committed configuration any more");
    }

    /// Ends the active definition, if there is one, and frees the name.
    private static Step ending(Entry entry, Option<OperatorWarning> event) {
        var tombstone = entry.tombstone();
        var witnesses = tombstone.isEmpty()
                        ? entry.definitionWitness()
                        : List.<ReadWitness<AetherKey>> of();

        return Step.step(StreamNameIndexKey.streamNameIndexKey(entry.address()),
                         Stream.concat(entry.configurations().stream(),
                                       witnesses.stream()).toList(),
                         Stream.concat(tombstone.stream(),
                                       Stream.of(entry.nameMutation(none()))).toList(),
                         event);
    }
}
