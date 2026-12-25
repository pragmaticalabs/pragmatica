// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.pragmatica.aether.cli.CliEnvironment;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.environment.SecretsProvider;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


sealed interface ConfigReferenceResolver {
    record unused() implements ConfigReferenceResolver {}

    Pattern REFERENCE_PATTERN = Pattern.compile("\\$\\{(env|secrets):([^}]+)}");

    static Result<String> resolveAll(String tomlContent) {
        return resolveAll(tomlContent, Option.none());
    }

    static Result<String> resolveAll(String tomlContent, Option<SecretsProvider> secretsProvider) {
        var matcher = REFERENCE_PATTERN.matcher(tomlContent);
        var unresolved = new LinkedHashSet<String>();
        var resolved = new ArrayList<ResolvedMatch>();

        collectMatches(matcher, unresolved, resolved, secretsProvider);
        if (!unresolved.isEmpty()) {
            return new ClusterConfigError.SecretResolutionFailed(formatUnresolved(unresolved)).result();
        }

        var unparseable = unparseableValues(tomlContent, resolved);

        if (!unparseable.isEmpty()) {
            return new ClusterConfigError.SecretResolutionFailed(formatUnresolved(unparseable)).result();
        }

        return success(applyReplacements(tomlContent, resolved));
    }

    /// #2066 — a resolved value is spliced into the TOML text before the TOML is parsed, so a real newline or quote in it
    /// (a PEM exported as-is) would surface later as a parse error naming no key. Refused here instead, naming the
    /// reference and the TOML key it sits under, and the one-line `\n`-escaped form that parses to the multi-line value.
    private static LinkedHashSet<String> unparseableValues(String tomlContent, ArrayList<ResolvedMatch> resolved) {
        return resolved.stream()
                       .filter(match -> !isSingleLineTomlSafe(match.value()))
                       .map(match -> describeUnparseable(tomlContent,
                                                         match.reference()))
                       .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static boolean isSingleLineTomlSafe(String value) {
        return value.indexOf('\n') < 0
               && value.indexOf('\r') < 0
               && value.indexOf('"') < 0;
    }

    private static String describeUnparseable(String tomlContent, String reference) {
        return reference
             + " (" + keyOf(tomlContent, reference)
             + ") -> the value contains a real newline or quote, which cannot sit in a TOML string."
             + " Write a multi-line value (a PEM) on one line with each newline as the two characters \\n,"
             + " e.g. -----BEGIN PRIVATE KEY-----\\nMIIE...\\n-----END PRIVATE KEY-----";
    }

    private static String keyOf(String tomlContent, String reference) {
        var line = Pattern.compile("(?m)^[ \\t]*([A-Za-z0-9_.\"-]+)[ \\t]*=[^\\n]*" + Pattern.quote(reference)).matcher(tomlContent);

        return line.find()
               ? "key '" + line.group(1) + "'"
               : "no key found on its line";
    }

    private static void collectMatches(Matcher matcher,
                                       LinkedHashSet<String> unresolved,
                                       ArrayList<ResolvedMatch> resolved,
                                       Option<SecretsProvider> secretsProvider) {
        while (matcher.find()) {
            var type = matcher.group(1);
            var name = matcher.group(2);
            var fullRef = matcher.group(0);

            resolveReference(type, name, fullRef, unresolved, resolved, secretsProvider);
        }
    }

    private static void resolveReference(String type,
                                         String name,
                                         String fullRef,
                                         LinkedHashSet<String> unresolved,
                                         ArrayList<ResolvedMatch> resolved,
                                         Option<SecretsProvider> secretsProvider) {
        var envVarName = resolveEnvVarName(type, name);
        var envValue = CliEnvironment.variable(envVarName);

        if (envValue.isPresent()) {
            envValue.onPresent(value -> resolved.add(new ResolvedMatch(fullRef, value)));

            return;
        }

        if ("secrets".equals(type)) {
            resolveViaProvider(secretsProvider, name, fullRef, envVarName, unresolved, resolved);

            return;
        }

        unresolved.add(fullRef + " -> env var " + envVarName + " not set");
    }

    private static void resolveViaProvider(Option<SecretsProvider> secretsProvider,
                                           String name,
                                           String fullRef,
                                           String envVarName,
                                           LinkedHashSet<String> unresolved,
                                           ArrayList<ResolvedMatch> resolved) {
        secretsProvider.onPresent(provider -> attemptProviderResolve(provider,
                                                                     name,
                                                                     fullRef,
                                                                     envVarName,
                                                                     unresolved,
                                                                     resolved))
                       .onEmpty(() -> unresolved.add(fullRef + " -> env var " + envVarName + " not set"));
    }

    @Contract
    private static void attemptProviderResolve(SecretsProvider provider,
                                               String name,
                                               String fullRef,
                                               String envVarName,
                                               LinkedHashSet<String> unresolved,
                                               ArrayList<ResolvedMatch> resolved) {
        provider.resolveSecret(name)
                .await()
                .onSuccess(value -> resolved.add(new ResolvedMatch(fullRef, value)))
                .onFailure(_ -> unresolved.add(fullRef + " -> env var " + envVarName + " not set"));
    }

    private static String resolveEnvVarName(String type, String name) {
        return "secrets".equals(type)
               ? "AETHER_" + name.toUpperCase(Locale.ROOT)
                                 .replace('-', '_')
               : name;
    }

    private static String formatUnresolved(LinkedHashSet<String> unresolved) {
        return String.join("; ", unresolved);
    }

    private static String applyReplacements(String content, ArrayList<ResolvedMatch> resolved) {
        var result = content;

        for (var match : resolved) {
            result = result.replace(match.reference(), match.value());
        }

        return result;
    }

    record ResolvedMatch(String reference, String value) {}
}
