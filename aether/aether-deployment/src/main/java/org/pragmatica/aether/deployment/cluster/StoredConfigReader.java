// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.StoredClusterConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// What a leader-side component acts on when the stored cluster configuration text cannot be read (#4398): the last readable configuration
/// this leadership has seen, else nothing ([#inForce], the topology manager), or nothing at once ([#exact], the community placement). The
/// operator is told once per unreadable text and component, and told when a readable one (or none) follows. Only a leader remembers and
/// warns: a follower reads too rarely for its last readable text to be a recent one.
record StoredConfigReader(Wording wording, AtomicReference<Memory> memory) {
    private static final Logger log = LoggerFactory.getLogger(StoredConfigReader.class);

    /// Which component reads, and what it tells the operator. The subject keeps the warnings of the two components apart.
    enum Wording {
        TOPOLOGY("cluster-config",
                 "no machine is provisioned from it, and workers are kept to the last readable configuration",
                 "no machine is provisioned from it, and no worker is retired or resized, because no readable configuration was seen",
                 "provisioning, retirement and scaling follow it"),
        COMMUNITIES("community-placement",
                    "no community placement operation is started or advanced",
                    "no community placement operation is started or advanced",
                    "community placement follows it");
        private final String subject;
        private final String withLastReadable;
        private final String withoutReadable;
        private final String recovered;
        Wording(String subject, String withLastReadable, String withoutReadable, String recovered) {
            this.subject = subject;
            this.withLastReadable = withLastReadable;
            this.withoutReadable = withoutReadable;
            this.recovered = recovered;
        }
    }

    /// `version` is the newest configuration version read, so a slow read of an older text changes nothing.
    record Memory(long version, Option<ClusterBootstrapConfig> lastReadable, Option<String> reported) {
        static final Memory EMPTY = memory(0L, Option.none(), Option.none());

        static Memory memory(long version, Option<ClusterBootstrapConfig> lastReadable, Option<String> reported) {
            return new Memory(version, lastReadable, reported);
        }

        Memory readable(long readVersion, Option<ClusterBootstrapConfig> config) {
            return readVersion < version
                   ? this
                   : memory(readVersion, config, Option.none());
        }

        Memory unreadable(long readVersion, Option<String> text) {
            return readVersion < version
                   ? this
                   : memory(readVersion, lastReadable, text);
        }
    }

    static StoredConfigReader storedConfigReader(Wording wording) {
        return new StoredConfigReader(wording, new AtomicReference<>(Memory.EMPTY));
    }

    /// The configuration to act on: none when no text is stored. A failure (the parse error) means the stored text cannot be read and this
    /// leadership has seen no readable one: the caller provisions, retires and resizes nothing.
    Result<Option<ClusterBootstrapConfig>> inForce(Option<ClusterConfigValue> committed,
                                                   boolean leading,
                                                   OperatorWarningSink sink) {
        var stored = StoredClusterConfig.storedClusterConfig(committed.flatMap(ClusterConfigValue::tomlContent));

        if (leading) {
            remember(committed, stored, sink);
        }

        return stored.fold(() -> Result.success(Option.none()),
                           config -> Result.success(Option.some(config)),
                           this::lastReadable);
    }

    /// The stored configuration itself, never an earlier one: none when no text is stored, the parse error when it cannot be read. The caller
    /// runs on the leader.
    Result<Option<ClusterBootstrapConfig>> exact(Option<ClusterConfigValue> committed, OperatorWarningSink sink) {
        var stored = StoredClusterConfig.storedClusterConfig(committed.flatMap(ClusterConfigValue::tomlContent));

        remember(committed, stored, sink);

        return stored.readable();
    }

    /// The leadership ended: the next one warns again, and does not act on a configuration it has not read itself.
    @Contract
    void clear() {
        memory.set(Memory.EMPTY);
    }

    // FER (degrade forward): guarantee: a broken text changes nothing the last readable one allowed. Mechanism: `memory`; the failure is not
    // lost, `remember` told the operator.
    private Result<Option<ClusterBootstrapConfig>> lastReadable(Cause cause) {
        return memory.get()
                     .lastReadable()
                     .fold(cause::result,
                           config -> Result.success(Option.some(config)));
    }

    @Contract
    private void remember(Option<ClusterConfigValue> committed, StoredClusterConfig stored, OperatorWarningSink sink) {
        var version = committed.map(ClusterConfigValue::configVersion).or(0L);

        stored.fold(() -> rememberReadable(version, Option.none(), sink),
                    config -> rememberReadable(version, Option.some(config), sink),
                    cause -> rememberUnreadable(version, committed.flatMap(ClusterConfigValue::tomlContent), cause, sink));
    }

    private boolean rememberReadable(long version, Option<ClusterBootstrapConfig> config, OperatorWarningSink sink) {
        var before = memory.getAndUpdate(known -> known.readable(version, config));
        var recovered = version >= before.version() && before.reported().isPresent();

        if (recovered) {
            OperatorWarnings.raise(log,
                                   sink,
                                   OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE,
                                   wording.subject,
                                   "The stored cluster configuration can be read again: {}",
                                   wording.recovered);
        }

        return recovered;
    }

    private boolean rememberUnreadable(long version, Option<String> text, Cause cause, OperatorWarningSink sink) {
        var before = memory.getAndUpdate(known -> known.unreadable(version, text));
        var unreported = version >= before.version() && !before.reported().equals(text);

        if (unreported) {
            OperatorWarnings.raise(log,
                                   sink,
                                   OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                                   wording.subject,
                                   "The stored cluster configuration cannot be read: {}: {}",
                                   before.lastReadable()
                                         .fold(() -> wording.withoutReadable,
                                               _ -> wording.withLastReadable),
                                   cause.message());
        }

        return unreported;
    }
}
