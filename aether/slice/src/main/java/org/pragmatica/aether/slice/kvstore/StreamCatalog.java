// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.resource.ResourceVersion;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamAddress.Source.Plain;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// The stream catalog as committed: what a stream name means ([StreamNameIndexKey]) and what the stream is ([StreamDefKey]), both derived from
/// the stream's committed configuration ([StreamConfigKey]). This type only reads and maps; the leader writes the rows.
///
/// A stream deleted and created again under one name is another stream: its configuration carries another incarnation, and its definition is
/// found under another uid. That is why [#resolve] compares incarnations and never answers from the name row alone. A create made from a
/// configuration that was read before the delete is the exception: it commits the deleted incarnation again, so it is the deleted stream again.
/// It keeps the uid if the leader did not act on the delete before, and gets another one if it did.
public sealed interface StreamCatalog {
    record unused() implements StreamCatalog {}

    /// The name has no usable catalog entry at this moment: the configuration is absent, its rows are not written yet, or they still describe
    /// an earlier stream of the name. Transient: the leader writes the rows of every committed configuration that has an address.
    record NotYetResolved(String configName, String message) implements Cause.Transient {
        private static final Fn1<NotYetResolved, String> FACTORY = Causes.forOneValue("Stream '%s' is not in the stream catalog yet",
                                                                                      NotYetResolved::new);

        public static NotYetResolved notYetResolved(String configName) {
            return FACTORY.apply(configName);
        }
    }

    /// The address a stored configuration name means. A name with a `:` is an address already; a bare alias is the plain stream of that name in
    /// the default namespace at the default version, and is refused when it is no resource name.
    static Result<StreamAddress> streamAddress(String configName) {
        return configName.indexOf(':') >= 0
               ? StreamAddress.streamAddress(configName)
               : ResourceAddress.resourceAddress(ResourceAddress.DEFAULT_NAMESPACE,
                                                 configName,
                                                 ResourceVersion.defaultVersion())
                                .flatMap(Plain::plain)
                                .map(StreamAddress.class::cast);
    }

    /// Every configuration name that means `address`, the full name first: the inverse of [#streamAddress].
    static List<String> configNames(StreamAddress address) {
        return address instanceof Plain plain && hasBareAlias(plain.address())
               ? List.of(address.asString(),
                         plain.address().name().value())
               : List.of(address.asString());
    }

    private static boolean hasBareAlias(ResourceAddress address) {
        return ResourceAddress.DEFAULT_NAMESPACE.equals(address.namespace().value()) && ResourceVersion.defaultVersion().equals(address.version());
    }

    /// The configuration rows, the rows derived from them and the records of declared losses, which go with their stream, read under one store monitor hold, so they are consistent with each other.
    static Map<AetherKey, AetherValue> rows(KVStore<AetherKey, AetherValue> kvStore) {
        return kvStore.snapshotWithRevision(StreamCatalog::isCatalogRow)
                      .entries();
    }

    private static boolean isCatalogRow(Object key) {
        return key instanceof StreamConfigKey || key instanceof StreamNameIndexKey || key instanceof StreamDefKey || key instanceof DeclaredLossKey;
    }

    /// The uid of the stream whose configuration is stored under `configName`. Answers only when the configuration exists, the name row names a
    /// uid, the definition under that uid is active, and definition and configuration carry the same incarnation, which is not 0. Every other
    /// state is [NotYetResolved], a name with no address included: the leader names those in an operator warning.
    ///
    /// Reads the whole store once, so it is for a lookup per consumer, not per record.
    static Result<StreamUid> resolve(KVStore<AetherKey, AetherValue> kvStore, String configName) {
        return activeUid(rows(kvStore), configName).toResult(NotYetResolved.notYetResolved(configName));
    }

    private static Option<StreamUid> activeUid(Map<AetherKey, AetherValue> rows, String configName) {
        return row(rows,
                   StreamConfigKey.streamConfigKey(configName),
                   StreamConfigValue.class).map(StreamConfigValue::config)
                  .map(StreamConfig::incarnation)
                  .filter(incarnation -> incarnation != StreamConfig.NO_INCARNATION)
                  .flatMap(incarnation -> activeUid(rows, configName, incarnation));
    }

    private static Option<StreamUid> activeUid(Map<AetherKey, AetherValue> rows, String configName, long incarnation) {
        return streamAddress(configName).option()
                            .flatMap(address -> namedUid(rows, address))
                            .filter(uid -> isActive(rows, uid, incarnation));
    }

    private static boolean isActive(Map<AetherKey, AetherValue> rows, StreamUid uid, long incarnation) {
        return definition(rows, uid).filter(definition -> isActive(definition, incarnation))
                         .isPresent();
    }

    private static boolean isActive(StreamDefValue definition, long incarnation) {
        return definition.state() == StreamLifecycleState.ACTIVE && definition.incarnation() == incarnation;
    }

    /// The uid the name row of `address` names, whatever the state of its definition.
    static Option<StreamUid> namedUid(Map<AetherKey, AetherValue> rows, StreamAddress address) {
        return row(rows, StreamNameIndexKey.streamNameIndexKey(address), StreamNameIndexValue.class).map(StreamNameIndexValue::uid);
    }

    /// The definition stored under `uid`, whatever its state.
    static Option<StreamDefValue> definition(Map<AetherKey, AetherValue> rows, StreamUid uid) {
        return row(rows, StreamDefKey.streamDefKey(uid), StreamDefValue.class);
    }

    private static <V extends AetherValue> Option<V> row(Map<AetherKey, AetherValue> rows,
                                                         AetherKey key,
                                                         Class<V> valueClass) {
        return option(rows.get(key)).filter(valueClass::isInstance)
                     .map(valueClass::cast);
    }

    /// The active definition `config` asks for. `createdAtMs` is a parameter because a configuration gets a new creation time whenever it is
    /// published again, while the creation time of a definition is part of the stream's identity.
    static StreamDefValue activeDefinition(StreamAddress address,
                                           StreamConfig config,
                                           String storageInstance,
                                           long createdAtMs) {
        return StreamDefValue.streamDefValue(address,
                                             config.partitions(),
                                             config.replicationFactor(),
                                             config.confirmationFactor(),
                                             storageInstance,
                                             declaredRetention(config),
                                             StreamLifecycleState.ACTIVE,
                                             createdAtMs,
                                             config.incarnation(),
                                             settings(config));
    }

    /// `definition` at the end of its life; nothing else changes.
    static StreamDefValue tombstoned(StreamDefValue definition) {
        return StreamDefValue.streamDefValue(definition.address(),
                                             definition.partitions(),
                                             definition.rf(),
                                             definition.cf(),
                                             definition.storageInstance(),
                                             definition.retention(),
                                             StreamLifecycleState.TOMBSTONED,
                                             definition.createdAtMs(),
                                             definition.incarnation(),
                                             definition.settings());
    }

    /// Only the limits the stream marks as declared. A configuration carries a value for every limit, because the ring is sized from them, and
    /// the parser fills the storage declaration with defaults too, unmarked. The declaration is therefore carried whole in [StreamSettings]
    /// and no limit is read from it here.
    private static Streams.RetentionPolicy declaredRetention(StreamConfig config) {
        var retention = config.retention();
        var declared = retention.declared();

        return Streams.RetentionPolicy.retentionPolicy(declaredLimit(declared.age(), retention.maxAgeMs()),
                                                       declaredLimit(declared.bytes(), retention.maxBytes()),
                                                       declaredLimit(declared.count(), retention.maxCount()),
                                                       isKeptUntilConsumed(config),
                                                       combinator(retention.mode()));
    }

    private static Option<Long> declaredLimit(boolean declared, long limit) {
        return declared
               ? some(limit)
               : none();
    }

    /// The filled-in truncation policy is the window, so `until_consumed` is always a declared one.
    private static boolean isKeptUntilConsumed(StreamConfig config) {
        return config.declaration()
                     .flatMap(StreamDeclaration::truncation)
                     .flatMap(TruncationDeclaration::policy)
                     .filter(TruncationPolicy.UNTIL_CONSUMED::equals)
                     .isPresent();
    }

    private static RetentionCombinator combinator(RetentionMode mode) {
        return switch (mode) {
            case ANY -> RetentionCombinator.ANY;
            case ALL -> RetentionCombinator.ALL;
            case UNKNOWN -> RetentionCombinator.UNKNOWN;
        };
    }

    private static StreamSettings settings(StreamConfig config) {
        return StreamSettings.streamSettings(config.maxEventSizeBytes(),
                                             config.consistencyMode(),
                                             config.compression(),
                                             config.encryptionKeyId(),
                                             config.declaration());
    }
}
