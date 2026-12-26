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
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// What a leader-side component acts on when the stored cluster configuration text cannot be read (#4398): the last readable configuration
/// this leadership has seen, else nothing ([#inForce], the topology manager), or nothing at once ([#exact], the community placement). The
/// operator is told once per unreadable text, whichever component reads it first (both share one instance), and told when a readable one (or
/// none) follows. A leader that reads a readable text first looks once in the event log for the warning of an earlier leader and closes it
/// there; while the log cannot be read or the recovery does not land, the next read of the configuration tries again. Only a leader remembers
/// and warns: a follower reads too rarely for its last readable text to be a recent one.
record StoredConfigReader(AtomicReference<Memory> memory, AtomicReference<OperatorWarningLog> warningLog) {
    private static final Logger log = LoggerFactory.getLogger(StoredConfigReader.class);
    private static final String SUBJECT = "cluster-config";

    private static final String KEPT = "no machine is provisioned from it, no community placement operation starts or advances, and workers are kept to the last readable configuration";

    private static final String NOTHING_READABLE = "no machine is provisioned from it, no community placement operation starts or advances, and no worker is retired or resized, because no readable configuration was seen";

    private static final String RAISED_EARLIER = "An earlier leader could not read the stored cluster configuration";
    private static final String READABLE_AGAIN = "The stored cluster configuration can be read again: {}";
    private static final String RECOVERED = "provisioning, retirement, scaling and community placement follow it";

    /// What this leadership knows of a warning that an earlier leader left open in the event log. SETTLED: there is none, or it was closed.
    enum EarlierWarning {
        UNKNOWN,
        ASKED,
        SETTLED
    }

    /// `version` is the newest configuration version read, so a slow read of an older text changes nothing. `earlier` is one cell per
    /// leadership, so an answer of the event log that arrives after [#clear] reaches only the leadership that asked.
    record Memory(long version,
                  Option<ClusterBootstrapConfig> lastReadable,
                  Option<String> reported,
                  AtomicReference<EarlierWarning> earlier) {
        static Memory memory() {
            return new Memory(0L, Option.none(), Option.none(), new AtomicReference<>(EarlierWarning.UNKNOWN));
        }

        Memory readable(long readVersion, Option<ClusterBootstrapConfig> config) {
            return readVersion < version
                   ? this
                   : new Memory(readVersion, config, Option.none(), earlier);
        }

        Memory unreadable(long readVersion, Option<String> text) {
            return readVersion < version
                   ? this
                   : new Memory(readVersion, lastReadable, text, earlier);
        }
    }

    static StoredConfigReader storedConfigReader() {
        return new StoredConfigReader(new AtomicReference<>(Memory.memory()),
                                      new AtomicReference<>(OperatorWarningLog.none()));
    }

    /// The event log in which a warning of an earlier leader is looked up and closed (default: none).
    @Contract
    void closeWarningsIn(OperatorWarningLog eventLog) {
        warningLog.set(eventLog);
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

    /// A leadership begins or ended: the next one warns again, and does not act on a configuration it has not read itself. Called at both ends,
    /// because a read of the earlier leadership can finish after that one ended.
    @Contract
    void clear() {
        memory.set(Memory.memory());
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
                                   SUBJECT,
                                   READABLE_AGAIN,
                                   RECOVERED);
            before.earlier().set(EarlierWarning.SETTLED);
        } else if (version >= before.version()) {
            closeEarlierWarning(before.earlier());
        }

        return recovered;
    }

    // FER (degrade forward): guarantee: a warning an earlier leader left open is closed while this leadership lasts, as soon as the log
    // answers and takes the recovery. Mechanism: a failed or refused attempt puts the cell back, and the next read of the configuration tries
    // again; the leader reads it on every reconcile pass.
    // The log is read and written on a pool thread, never on the caller's: the caller can hold the topology manager's monitor, and a local log
    // read resolves at once and the write waits for the disk. Not `continueOn().flatMap(..)`: a step attached after that hop has resolved
    // runs on the caller.
    @Contract
    private void closeEarlierWarning(AtomicReference<EarlierWarning> earlier) {
        if (earlier.compareAndSet(EarlierWarning.UNKNOWN, EarlierWarning.ASKED)) {
            Promise.<Boolean> promise(settled -> closeInLog(earlier).onResult(settled::resolve)).onResult(closed -> settle(earlier,
                                                                                                                           closed.or(false)));
        }
    }

    private Promise<Boolean> closeInLog(AtomicReference<EarlierWarning> earlier) {
        return warningLog.get()
                         .openInLog(OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                                    OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE,
                                    SUBJECT)
                         .flatMap(open -> closeIfOpen(open, earlier));
    }

    @Contract
    private static void settle(AtomicReference<EarlierWarning> earlier, boolean closed) {
        earlier.compareAndSet(EarlierWarning.ASKED,
                              closed
                              ? EarlierWarning.SETTLED
                              : EarlierWarning.UNKNOWN);
    }

    /// `true` when no warning of an earlier leader is left open.
    private Promise<Boolean> closeIfOpen(boolean open, AtomicReference<EarlierWarning> earlier) {
        if (!open) {
            return Promise.success(true);
        }

        return stillReadable(earlier)
               ? warningLog.get()
                           .raiseClosing(OperatorWarnings.event(OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                                                                SUBJECT,
                                                                RAISED_EARLIER),
                                         OperatorWarnings.event(OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE,
                                                                SUBJECT,
                                                                READABLE_AGAIN,
                                                                RECOVERED))
                           .onSuccess(StoredConfigReader::logClosed)
               : Promise.success(false);
    }

    /// The text can have broken again, or the leadership ended, while the log was read.
    private boolean stillReadable(AtomicReference<EarlierWarning> earlier) {
        var now = memory.get();

        return now.earlier() == earlier && now.reported()
                                              .isEmpty();
    }

    @Contract
    private static void logClosed(boolean closed) {
        if (closed) {
            log.info("The stored cluster configuration can be read again: closed the warning of an earlier leader");
        }
    }

    private boolean rememberUnreadable(long version, Option<String> text, Cause cause, OperatorWarningSink sink) {
        var before = memory.getAndUpdate(known -> known.unreadable(version, text));
        var unreported = version >= before.version() && !before.reported().equals(text);

        if (unreported) {
            OperatorWarnings.raise(log,
                                   sink,
                                   OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                                   SUBJECT,
                                   "The stored cluster configuration cannot be read: {}: {}",
                                   before.lastReadable().fold(() -> NOTHING_READABLE, _ -> KEPT),
                                   cause);
        }

        return unreported;
    }
}
