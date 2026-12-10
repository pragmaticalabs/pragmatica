// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


public final class WorkerConfigLoader {
    private WorkerConfigLoader() {}

    public static Result<WorkerConfig> load(Path path) {
        return TomlParser.parseFile(path).flatMap(WorkerConfigLoader::fromDocument);
    }

    public static Result<WorkerConfig> loadFromString(String content) {
        return TomlParser.parse(content).flatMap(WorkerConfigLoader::fromDocument);
    }

    // #1455: the typed reads below answer Option and take a default for a present-but-wrong-typed
    // value; the document records those reads and the load refuses here naming every one.
    private static Result<WorkerConfig> fromDocument(TomlDocument doc) {
        return assembleFromDocument(doc).flatMap(config -> doc.requireNoTypeMismatches()
                                                              .map(_ -> config));
    }

    private static Result<WorkerConfig> assembleFromDocument(TomlDocument doc) {
        var coreNodes = parseCoreNodes(doc);
        var clusterPort = doc.getInt("worker", "cluster_port").or(WorkerConfig.DEFAULT_CLUSTER_PORT);
        var swimSettings = parseSwimSettings(doc);
        var sliceConfig = parseSliceConfig(doc);
        var groupName = doc.getString("worker", "group_name").or(WorkerConfig.DEFAULT_GROUP_NAME);
        var zone = doc.getString("worker", "zone").or(WorkerConfig.DEFAULT_ZONE);
        var removedKeys = refuseRemovedKeys(doc);
        var heartbeatInterval = parseTimeSpanOrMs(doc,
                                                  "worker",
                                                  "heartbeat_interval",
                                                  "heartbeat_interval_ms",
                                                  WorkerConfig.DEFAULT_HEARTBEAT_INTERVAL);
        var heartbeatTimeout = parseTimeSpanOrMs(doc,
                                                 "worker",
                                                 "heartbeat_timeout",
                                                 "heartbeat_timeout_ms",
                                                 WorkerConfig.DEFAULT_HEARTBEAT_TIMEOUT);
        var advertiseAddress = doc.getString("worker", "advertise_address").or(WorkerConfig.DEFAULT_ADVERTISE_ADDRESS);
        var metricsAggregation = parseTimeSpanOrMs(doc,
                                                   "worker",
                                                   "metrics_aggregation",
                                                   "metrics_aggregation_interval_ms",
                                                   WorkerConfig.DEFAULT_METRICS_AGGREGATION);

        return swimSettings.flatMap(swim -> sliceConfig.flatMap(slice -> removedKeys.flatMap(_ -> assembleConfig(coreNodes,
                                                                                                                 clusterPort,
                                                                                                                 swim,
                                                                                                                 slice,
                                                                                                                 groupName,
                                                                                                                 zone,
                                                                                                                 heartbeatInterval,
                                                                                                                 heartbeatTimeout,
                                                                                                                 advertiseAddress,
                                                                                                                 metricsAggregation))));
    }

    /// #673 (DELETE ruling, 2026-09-14): `max_group_size` gated the worker group-splitting chain,
    /// which was never wired — communities are minted one per source — so the key changed nothing
    /// while being accepted. A present key is refused at parse (PF-style, as #675's PF-26 does for a
    /// silently-ignored `replacement_ceiling`): an inert key that stays accepted is exactly the
    /// defect this ticket names, and pre-GA an honest break beats a lie.
    ///
    /// PRESENCE is the trigger, not type, which is why this reads the key via `getString` and not
    /// `getInt`. `TomlDocument.getInt` yields `none()` for a boolean, float, array or unparseable
    /// string, so keying the refusal on it would silently ACCEPT `max_group_size = 3.5` while the
    /// docs say the key is refused — a key documented as refused but still accepted is worse than
    /// either state alone. `getString` maps any present value through `toString`, so it is present
    /// exactly when the key is, and the offending value still reaches the message.
    private static Result<Unit> refuseRemovedKeys(TomlDocument doc) {
        return refuseMaxGroupSize(doc).flatMap(_ -> refuseSwimPort(doc));
    }

    private static Result<Unit> refuseMaxGroupSize(TomlDocument doc) {
        return doc.getString("worker", "max_group_size")
                  .map(value -> Causes.cause("[worker] max_group_size = " + value
                                            + " is not supported: the key was removed in #673 (worker group splitting was never "
                                            + "wired; communities are one per source). Remove the key.").<Unit> result())
                  .or(Result.unitResult());
    }

    /// #3899: SWIM no longer has a port of its own; it shares the cluster port. A leftover `swim_port` would be silently
    /// ignored (an operator would believe SWIM listens there and open the wrong firewall rule), so it is refused naming the
    /// removal. Presence, not type, is the trigger, for the reason given at [#refuseRemovedKeys].
    private static Result<Unit> refuseSwimPort(TomlDocument doc) {
        return doc.getString("worker", "swim_port")
                  .map(value -> Causes.cause("[worker] swim_port = " + value
                                            + " is not supported: the key was removed in #3899 (SWIM now shares the UDP "
                                            + "port of cluster_port with QUIC). Remove the key and open cluster_port for UDP.").<Unit> result())
                  .or(Result.unitResult());
    }

    private static Result<WorkerConfig> assembleConfig(List<String> coreNodes,
                                                       int clusterPort,
                                                       SwimSettings swimSettings,
                                                       SliceConfig sliceConfig,
                                                       String groupName,
                                                       String zone,
                                                       TimeSpan heartbeatInterval,
                                                       TimeSpan heartbeatTimeout,
                                                       String advertiseAddress,
                                                       TimeSpan metricsAggregation) {
        return WorkerConfig.workerConfig(coreNodes,
                                         clusterPort,
                                         swimSettings,
                                         sliceConfig,
                                         groupName,
                                         zone,
                                         heartbeatInterval,
                                         heartbeatTimeout,
                                         advertiseAddress,
                                         metricsAggregation);
    }

    private static List<String> parseCoreNodes(TomlDocument doc) {
        return doc.getStringList("worker", "core_nodes")
                  .or(List.of());
    }

    @SuppressWarnings("JBCT-STY-05")
    private static Result<SwimSettings> parseSwimSettings(TomlDocument doc) {
        if (!doc.hasSection("worker.swim")) {
            return success(SwimSettings.swimSettings());
        }

        var period = parseTimeSpanOrMs(doc, "worker.swim", "period", "period_ms", SwimSettings.DEFAULT_PERIOD);
        var probeTimeout = parseTimeSpanOrMs(doc,
                                             "worker.swim",
                                             "probe_timeout",
                                             "probe_timeout_ms",
                                             SwimSettings.DEFAULT_PROBE_TIMEOUT);
        var indirectProbes = doc.getInt("worker.swim", "indirect_probes").or(SwimSettings.DEFAULT_INDIRECT_PROBES);
        var suspectTimeout = parseTimeSpanOrMs(doc,
                                               "worker.swim",
                                               "suspect_timeout",
                                               "suspect_timeout_ms",
                                               SwimSettings.DEFAULT_SUSPECT_TIMEOUT);
        var maxPiggyback = doc.getInt("worker.swim", "max_piggyback").or(SwimSettings.DEFAULT_MAX_PIGGYBACK);

        return SwimSettings.swimSettings(period, probeTimeout, indirectProbes, suspectTimeout, maxPiggyback);
    }

    @SuppressWarnings("JBCT-STY-05")
    private static Result<SliceConfig> parseSliceConfig(TomlDocument doc) {
        return doc.getStringList("slice", "repositories")
                  .map(SliceConfig::sliceConfigFromNames)
                  .or(success(SliceConfig.sliceConfig()));
    }

    private static TimeSpan parseTimeSpanOrMs(TomlDocument doc,
                                              String section,
                                              String stringKey,
                                              String msKey,
                                              TimeSpan defaultValue) {
        var fromString = doc.getParsed(section,
                                       stringKey,
                                       "a duration such as 30s",
                                       v -> org.pragmatica.lang.parse.TimeSpan.timeSpan(v)
                                                                              .option())
                            .map(ts -> TimeSpan.fromDuration(ts.duration()));

        if (fromString.isPresent()) {
            return fromString.unwrap();
        }

        return doc.getLong(section, msKey)
                  .map(ms -> timeSpan(ms).millis())
                  .or(defaultValue);
    }
}
