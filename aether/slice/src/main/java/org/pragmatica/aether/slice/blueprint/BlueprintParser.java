// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.DeploymentConfig.CanaryStageConfig;
import org.pragmatica.aether.slice.blueprint.DeploymentConfig.Strategy;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.io.FileOps.readString;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.utils.Causes.cause;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-LAM-01", "JBCT-LAM-02", "JBCT-LAM-03", "JBCT-NEST-01", "JBCT-UTIL-02", "JBCT-ZONE-03", "JBCT-RET-05"})
public interface BlueprintParser {
    Fn1<Cause, String> FILE_ERROR = Causes.forOneValue("Failed to read file: %s");
    Cause MISSING_ID = cause("Missing blueprint id");
    Fn1<Cause, String> INVALID_SLICE = Causes.forOneValue("Invalid slice definition: %s");
    Fn1<Cause, String> MISSING_ARTIFACT = Causes.forOneValue("Missing artifact for slice: %s");
    Fn1<Cause, String> INVALID_ARTIFACT = Causes.forOneValue("Invalid artifact format: %s");

    static Result<Blueprint> parse(String dsl) {
        return option(dsl).filter(s -> !s.isBlank())
                     .toResult(MISSING_ID)
                     .flatMap(content -> TomlParser.parse(content)
                                                   .mapError(cause -> cause("TOML parse error: " + cause.clientMessage()))
                                                   .flatMap(BlueprintParser::parseDocument));
    }

    static Result<Blueprint> parseFile(Path path) {
        return readString(path).mapError(e -> FILE_ERROR.apply(e.clientMessage()))
                         .flatMap(BlueprintParser::parse);
    }

    private static Result<Blueprint> parseDocument(TomlDocument written) {
        var doc = expandDeploymentInlineTables(written);
        var idOpt = doc.getString("", "id");

        if (idOpt.isEmpty()) {
            return MISSING_ID.result();
        }

        var securityOverrides = parseSecurityOverrides(doc);
        // #1455: the `[deployment]` typed reads answer Option and default a present-but-wrong-typed
        // value; the document records those reads and the parse refuses here naming every one.
        return BlueprintId.blueprintId(idOpt.unwrap())
                          .flatMap(id -> parseSlices(doc).flatMap(slices -> Blueprint.blueprint(id,
                                                                                                slices,
                                                                                                parseDeploymentConfig(doc),
                                                                                                securityOverrides)))
                          .flatMap(blueprint -> doc.requireNoTypeMismatches()
                                                   .map(_ -> blueprint));
    }

    /// #4397: rewrites the inline spellings of the deployment table and of its `canary` table into the sections the
    /// header and dotted-key spellings produce, so one set of reads covers them all. Runs before any typed read: the
    /// rewritten document records its own type mismatches.
    private static TomlDocument expandDeploymentInlineTables(TomlDocument doc) {
        return expandInlineTable(expandInlineTable(doc, "", "deployment", "deployment"),
                                 "deployment",
                                 "canary",
                                 "deployment.canary");
    }

    private static TomlDocument expandInlineTable(TomlDocument doc, String section, String key, String target) {
        return doc.getInlineTable(section, key)
                  .map(table -> withEntries(doc, target, table))
                  .or(doc);
    }

    private static TomlDocument withEntries(TomlDocument doc, String section, Map<String, Object> table) {
        var result = doc;

        for (var entry : table.entrySet()) {
            result = withEntry(result, section, entry.getKey(), entry.getValue());
        }

        return result;
    }

    /// A dotted key inside an inline table (`canary.stages`) names a sub-section.
    private static TomlDocument withEntry(TomlDocument doc, String section, String key, Object value) {
        var dot = key.lastIndexOf('.');

        return dot < 0
               ? doc.with(section, key, value)
               : doc.with(section + "." + key.substring(0, dot), key.substring(dot + 1), value);
    }

    private static Option<DeploymentConfig> parseDeploymentConfig(TomlDocument doc) {
        var strategyOpt = doc.getParsed("deployment",
                                        "strategy",
                                        "one of: rolling, canary, blue-green",
                                        BlueprintParser::parseStrategy);
        var declaredSchemaRequired = doc.getBoolean("deployment", "schema_required");
        // #4397: `schema_required` is in force on its own; a table with neither key is ignored.
        if (strategyOpt.isEmpty() && declaredSchemaRequired.isEmpty()) {
            return none();
        }

        var strategy = strategyOpt.or(Strategy.ROLLING);
        var maxErrorRate = doc.getDouble("deployment", "max_error_rate").or(0.01);
        var maxLatencyMs = doc.getLong("deployment", "max_latency_ms").or(500L);
        var drainTimeoutMs = doc.getLong("deployment", "drain_timeout_ms").or(300_000L);
        var stages = parseCanaryStages(doc);
        var schemaRequired = declaredSchemaRequired.or(true);

        return some(DeploymentConfig.deploymentConfig(strategy,
                                                      stages,
                                                      maxErrorRate,
                                                      maxLatencyMs,
                                                      drainTimeoutMs,
                                                      schemaRequired));
    }

    private static Option<Strategy> parseStrategy(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "rolling" -> some(Strategy.ROLLING);
            case "canary" -> some(Strategy.CANARY);
            case "blue-green", "blue_green" -> some(Strategy.BLUE_GREEN);
            default -> none();
        };
    }

    private static List<CanaryStageConfig> parseCanaryStages(TomlDocument doc) {
        return doc.getTableArray("deployment.canary.stages")
                  .orElse(() -> inlineCanaryStages(doc))
                  .map(BlueprintParser::toCanaryStageConfigs)
                  .or(DeploymentConfig.defaultCanaryStages());
    }

    /// `stages = [{...}, {...}]`, the inline spelling of `[[deployment.canary.stages]]`.
    @SuppressWarnings("unchecked")
    private static Option<List<Map<String, Object>>> inlineCanaryStages(TomlDocument doc) {
        return doc.rawValue("deployment.canary", "stages")
                  .filter(value -> value instanceof List<?>)
                  .map(value -> (List<Map<String, Object>>) value);
    }

    private static List<CanaryStageConfig> toCanaryStageConfigs(List<Map<String, Object>> entries) {
        return entries.stream()
                      .map(BlueprintParser::toCanaryStageConfig)
                      .toList();
    }

    private static CanaryStageConfig toCanaryStageConfig(Map<String, Object> entry) {
        var trafficPercent = entry.get("traffic_percent") instanceof Number n
                             ? n.intValue()
                             : 5;
        var observationMinutes = entry.get("observation_minutes") instanceof Number n
                                 ? n.intValue()
                                 : 5;

        return CanaryStageConfig.canaryStageConfig(trafficPercent, observationMinutes);
    }

    private static Result<List<SliceSpec>> parseSlices(TomlDocument doc) {
        return doc.getTableArray("slices")
                  .map(BlueprintParser::parseSliceArray)
                  .or(success(List.of()));
    }

    private static Result<List<SliceSpec>> parseSliceArray(List<Map<String, Object>> sliceEntries) {
        var slices = new ArrayList<SliceSpec>();
        var index = 0;

        for (var entry : sliceEntries) {
            var result = parseSliceEntry(entry, index);

            if (result.isFailure()) {
                return result.map(_ -> List.<SliceSpec> of());
            }

            slices.add(result.unwrap());
            index++;
        }

        return success(slices);
    }

    private static Result<SliceSpec> parseSliceEntry(Map<String, Object> entry, int index) {
        return option(entry.get("artifact")).toResult(MISSING_ARTIFACT.apply("slices[" + index + "]"))
                     .flatMap(artifactObj -> {
                                  var artifactStr = artifactObj.toString();
                                  var instanceCount = entry.get("instances") instanceof Number n
                                                      ? n.intValue()
                                                      : SliceSpec.DEFAULT_INSTANCES;

                                  return Artifact.artifact(artifactStr)
                                                 .mapError(_ -> INVALID_ARTIFACT.apply(artifactStr))
                                                 .flatMap(artifact -> parseMinAvailable(entry, instanceCount).flatMap(minAvail -> SliceSpec.sliceSpec(artifact,
                                                                                                                                                      instanceCount,
                                                                                                                                                      minAvail,
                                                                                                                                                      parseMaxInstances(entry),
                                                                                                                                                      parseOptionalDouble(entry,
                                                                                                                                                                          "scaleUpThreshold"),
                                                                                                                                                      parseOptionalDouble(entry,
                                                                                                                                                                          "scaleDownThreshold"))));
                              });
    }

    private static Result<Integer> parseMinAvailable(Map<String, Object> entry, int instanceCount) {
        if (entry.get("minAvailable") instanceof Number n) {
            return success(n.intValue());
        }

        return success(Math.ceilDiv(instanceCount, 2));
    }

    private static Option<Integer> parseMaxInstances(Map<String, Object> entry) {
        return entry.get("maxInstances") instanceof Number n
               ? some(n.intValue())
               : none();
    }

    private static Option<Double> parseOptionalDouble(Map<String, Object> entry, String key) {
        return entry.get(key) instanceof Number n
               ? some(n.doubleValue())
               : none();
    }

    Set<String> KNOWN_SECTIONS = Set.of("",
                                        "slices",
                                        "security",
                                        "security.overrides",
                                        "resources",
                                        "config",
                                        "deployment");

    Set<String> KNOWN_TABLE_ARRAYS = Set.of("slices", "deployment.canary.stages");

    /// Whether `toml` holds a `[deployment]` table in any form. Text that does not parse holds none.
    static boolean declaresDeploymentTable(String toml) {
        return TomlParser.parse(toml)
                         .map(BlueprintParser::hasDeploymentTable)
                         .or(false);
    }

    private static boolean hasDeploymentTable(TomlDocument doc) {
        return doc.getInlineTable("", "deployment")
                  .isPresent() || Stream.concat(doc.sectionNames().stream(),
                                                doc.tableArrayNames().stream())
                                        .anyMatch(name -> name.equals("deployment") || name.startsWith("deployment."));
    }

    static List<String> detectUnrecognizedSections(String dsl) {
        var parseResult = option(dsl).filter(s -> !s.isBlank())
                                .toResult(MISSING_ID)
                                .flatMap(content -> TomlParser.parse(content).mapError(cause -> cause("TOML parse error: " + cause.message())));

        return parseResult.fold(_ -> List.of(), BlueprintParser::collectUnrecognizedSections);
    }

    private static List<String> collectUnrecognizedSections(TomlDocument doc) {
        var warnings = new ArrayList<String>();

        doc.sectionNames()
           .stream()
           .filter(name -> !KNOWN_SECTIONS.contains(name))
           .filter(name -> !name.startsWith("deployment."))
           .filter(name -> !name.startsWith("security."))
           .sorted()
           .forEach(name -> warnings.add("Unrecognized config section: [" + name + "]"));
        doc.tableArrayNames()
           .stream()
           .filter(name -> !KNOWN_TABLE_ARRAYS.contains(name))
           .sorted()
           .forEach(name -> warnings.add("Unrecognized config table array: [[" + name + "]]"));

        return List.copyOf(warnings);
    }

    private static SecurityOverrides parseSecurityOverrides(TomlDocument doc) {
        var policy = doc.getParsed("security",
                                   "override_policy",
                                   "one of: strengthen_only, full, none",
                                   SecurityOverridePolicy::securityOverridePolicy)
                        .or(SecurityOverridePolicy.STRENGTHEN_ONLY);
        var overrideMap = doc.getSection("security.overrides");

        if (overrideMap.isEmpty()) {
            return SecurityOverrides.securityOverrides(List.of(), policy);
        }

        return SecurityOverrides.fromMap(overrideMap, policy);
    }
}
