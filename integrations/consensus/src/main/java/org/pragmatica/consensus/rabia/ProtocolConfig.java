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

import java.nio.file.Path;
import java.util.function.LongSupplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Configuration for the Rabia consensus engine.
///
/// @param cleanupInterval      Interval for cleaning up old phase data
/// @param syncRetryInterval    Interval for retrying synchronization attempts
/// @param removeOlderThanPhases Number of phases to retain before cleanup
/// @param maxPendingBatches    Maximum number of pending batches before rejecting proposals
/// @param applyTimeout         Upper bound on how long [org.pragmatica.consensus.rabia.RabiaEngine#apply]
///                             waits for a submitted batch to reach consensus and be answered.
///                             Without it the returned promise has no timeout and a batch that
///                             is never answered (e.g. the engine pauses mid-flight, or the
///                             correlation answer is dropped) hangs the caller forever.
/// @param decisionGapTimeout   How long a Decision that arrives past a missing slot waits, buffered, for
///                             that slot to be applied in order before the replica gives up and resyncs
///                             from a snapshot. Ordinary reordering resolves well inside it; a slot that
///                             is lost outright (#1683) is repaired when it expires.
/// @param participationMarker #1212 — this node's durable first-boot marker, when the deployment
///                             supplies one. `Option.none()` means the node's history is UNKNOWN and
///                             it is held to the amnesiac's adoption bound, which is exactly #1171's
///                             behaviour. Absence NEVER relaxes anything; see [ParticipationMarker].
/// @param identityLedgerFile  #2429 — where this node keeps its identity ledger, when the deployment states it
///                             (the in-JVM harness does, so the file survives a stop/start of the same node id).
///                             `Option.none()` means the node derives the location from its storage configuration.
/// @param submissionClock     #4334 — the clock of the node's submission ids ([SubmissionIds]), in milliseconds since the
///                             epoch: the system clock, unless an in-JVM harness gives its nodes different ones.
public record ProtocolConfig(TimeSpan cleanupInterval,
                             TimeSpan syncRetryInterval,
                             long removeOlderThanPhases,
                             int maxPendingBatches,
                             TimeSpan applyTimeout,
                             TimeSpan decisionGapTimeout,
                             Option<ParticipationMarker> participationMarker,
                             Option<Path> identityLedgerFile,
                             LongSupplier submissionClock) {
    private static final LongSupplier SYSTEM_CLOCK = System::currentTimeMillis;

    /// The shape before the identity ledger had a location: the node derives its own (`identityLedgerFile` absent).
    public ProtocolConfig(TimeSpan cleanupInterval,
                          TimeSpan syncRetryInterval,
                          long removeOlderThanPhases,
                          int maxPendingBatches,
                          TimeSpan applyTimeout,
                          TimeSpan decisionGapTimeout,
                          Option<ParticipationMarker> participationMarker) {
        this(cleanupInterval,
             syncRetryInterval,
             removeOlderThanPhases,
             maxPendingBatches,
             applyTimeout,
             decisionGapTimeout,
             participationMarker,
             Option.none(),
             SYSTEM_CLOCK);
    }

    /// Returns this configuration with another decision-gap timeout.
    public ProtocolConfig withDecisionGapTimeout(TimeSpan timeout) {
        return new ProtocolConfig(cleanupInterval,
                                  syncRetryInterval,
                                  removeOlderThanPhases,
                                  maxPendingBatches,
                                  applyTimeout,
                                  timeout,
                                  participationMarker,
                                  identityLedgerFile,
                                  submissionClock);
    }

    /// Returns this configuration with another clock for the node's submission ids.
    public ProtocolConfig withSubmissionClock(LongSupplier clock) {
        return new ProtocolConfig(cleanupInterval,
                                  syncRetryInterval,
                                  removeOlderThanPhases,
                                  maxPendingBatches,
                                  applyTimeout,
                                  decisionGapTimeout,
                                  participationMarker,
                                  identityLedgerFile,
                                  clock);
    }

    /// Validates and creates a ProtocolConfig.
    public static Result<ProtocolConfig> protocolConfig(TimeSpan cleanupInterval,
                                                        TimeSpan syncRetryInterval,
                                                        long removeOlderThanPhases,
                                                        int maxPendingBatches) {
        return protocolConfig(cleanupInterval,
                              syncRetryInterval,
                              removeOlderThanPhases,
                              maxPendingBatches,
                              DEFAULT_APPLY_TIMEOUT);
    }

    /// Validates and creates a ProtocolConfig with an explicit apply timeout.
    public static Result<ProtocolConfig> protocolConfig(TimeSpan cleanupInterval,
                                                        TimeSpan syncRetryInterval,
                                                        long removeOlderThanPhases,
                                                        int maxPendingBatches,
                                                        TimeSpan applyTimeout) {
        return Result.all(validatePositive(cleanupInterval, "cleanupInterval"),
                          validatePositive(syncRetryInterval, "syncRetryInterval"),
                          validatePositive(removeOlderThanPhases, "removeOlderThanPhases"),
                          validatePositive(maxPendingBatches, "maxPendingBatches"),
                          validatePositive(applyTimeout, "applyTimeout")).map((cleanup, sync, phases, maxPending, apply) -> new ProtocolConfig(cleanup,
                                                                                                                                               sync,
                                                                                                                                               phases,
                                                                                                                                               maxPending.intValue(),
                                                                                                                                               apply,
                                                                                                                                               DEFAULT_DECISION_GAP_TIMEOUT,
                                                                                                                                               Option.none(),
                                                                                                                                               Option.none(),
                                                                                                                                               SYSTEM_CLOCK));
    }

    private static Result<TimeSpan> validatePositive(TimeSpan value, String name) {
        return Option.option(value)
                     .filter(v -> v.nanos() > 0)
                     .toResult(ConfigError.invalidTimeSpan(name));
    }

    private static Result<Long> validatePositive(long value, String name) {
        return value > 0
               ? Result.success(value)
               : ConfigError.invalidValue(name, value).result();
    }

    /// Default cleanup interval.
    public static final TimeSpan DEFAULT_CLEANUP_INTERVAL = timeSpan(60).seconds();
    /// Default sync retry interval.
    public static final TimeSpan DEFAULT_SYNC_RETRY_INTERVAL = timeSpan(5).seconds();
    /// Default number of phases to retain.
    public static final long DEFAULT_REMOVE_OLDER_THAN_PHASES = 100;
    /// Default maximum pending batches before backpressure kicks in.
    public static final int DEFAULT_MAX_PENDING_BATCHES = 1000;
    /// Default upper bound on `RabiaEngine.apply`.
    ///
    /// Set to 30s, aligned with `DHTConfig.DEFAULT_TIMEOUT` and the rest of the deploy
    /// pipeline. Consensus commit under bootstrap + parallel-suite load can be slow
    /// (sync phase, leader settling, QUIC connection establishment), so this is a
    /// deliberately GENEROUS upper bound: its purpose is to convert a permanently-stuck
    /// batch (never answered) into a clear `ConsensusError.ApplyTimeout` failure rather
    /// than a forever-pending promise, NOT to enforce a tight latency SLA.
    public static final TimeSpan DEFAULT_APPLY_TIMEOUT = timeSpan(30).seconds();
    /// Default wait for a missing slot before a buffered later Decision forces a snapshot resync.
    /// The wait costs nothing while the slot is merely reordered and bounds the stall when it is lost.
    public static final TimeSpan DEFAULT_DECISION_GAP_TIMEOUT = timeSpan(2).seconds();

    /// Creates a default (production) configuration.
    /// Supports `SYNC_RETRY_INTERVAL_MS` environment variable override for E2E testing.
    public static ProtocolConfig defaultConfig() {
        var syncRetryMs = System.getenv("SYNC_RETRY_INTERVAL_MS");
        var syncRetry = syncRetryMs != null
                        ? timeSpan(Long.parseLong(syncRetryMs)).millis()
                        : DEFAULT_SYNC_RETRY_INTERVAL;

        return new ProtocolConfig(DEFAULT_CLEANUP_INTERVAL,
                                  syncRetry,
                                  DEFAULT_REMOVE_OLDER_THAN_PHASES,
                                  DEFAULT_MAX_PENDING_BATCHES,
                                  DEFAULT_APPLY_TIMEOUT,
                                  DEFAULT_DECISION_GAP_TIMEOUT,
                                  Option.none(),
                                  Option.none(),
                                  SYSTEM_CLOCK);
    }

    /// Creates a configuration from explicit values, with defaults for unspecified parameters.
    /// Intended for wiring from external configuration (e.g., TOML).
    public static ProtocolConfig consensusConfig(TimeSpan cleanupInterval, TimeSpan syncRetryInterval) {
        return consensusConfig(cleanupInterval, syncRetryInterval, Option.none());
    }

    /// #1212 — as above, carrying this node's durable first-boot marker.
    public static ProtocolConfig consensusConfig(TimeSpan cleanupInterval,
                                                 TimeSpan syncRetryInterval,
                                                 Option<ParticipationMarker> participationMarker) {
        return new ProtocolConfig(cleanupInterval,
                                  syncRetryInterval,
                                  DEFAULT_REMOVE_OLDER_THAN_PHASES,
                                  DEFAULT_MAX_PENDING_BATCHES,
                                  DEFAULT_APPLY_TIMEOUT,
                                  DEFAULT_DECISION_GAP_TIMEOUT,
                                  participationMarker,
                                  Option.none(),
                                  SYSTEM_CLOCK);
    }

    /// Creates a test configuration with faster intervals.
    public static ProtocolConfig testConfig() {
        return testConfig(Option.none());
    }

    /// #1212 — a test configuration carrying a durable first-boot marker. The in-JVM harness
    /// (`EmberCluster`) is the only caller that has one to supply: it CREATES the nodes, and only
    /// whatever creates a node can know that it is new.
    public static ProtocolConfig testConfig(Option<ParticipationMarker> participationMarker) {
        return testConfig(participationMarker, Option.none());
    }

    /// #2429 — as above, also stating where the node keeps its identity ledger: the harness gives each node id a
    /// restart-stable file, so a node that is stopped and started again finds what it had retired.
    public static ProtocolConfig testConfig(Option<ParticipationMarker> participationMarker,
                                            Option<Path> identityLedgerFile) {
        return new ProtocolConfig(timeSpan(60).seconds(),
                                  timeSpan(100).millis(),
                                  100,
                                  DEFAULT_MAX_PENDING_BATCHES,
                                  DEFAULT_APPLY_TIMEOUT,
                                  DEFAULT_DECISION_GAP_TIMEOUT,
                                  participationMarker,
                                  identityLedgerFile,
                                  SYSTEM_CLOCK);
    }

    /// Configuration validation errors.
    public sealed interface ConfigError extends Cause {
        record InvalidTimeSpan(String field) implements ConfigError {
            @Override
            public String message() {
                return field + " must be a positive duration";
            }
        }

        record InvalidValue(String field, long value) implements ConfigError {
            @Override
            public String message() {
                return field + " must be positive, got: " + value;
            }
        }

        static ConfigError invalidTimeSpan(String field) {
            return new InvalidTimeSpan(field);
        }

        static ConfigError invalidValue(String field, long value) {
            return new InvalidValue(field, value);
        }
    }
}
