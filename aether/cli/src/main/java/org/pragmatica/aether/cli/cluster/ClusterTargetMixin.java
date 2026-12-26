// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.charset.CharacterCodingException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.CliEnvironment;
import org.pragmatica.aether.cli.NonBlankTarget;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


public class ClusterTargetMixin {
    private static final String API_KEY_FILE_NAME = "api-key";
    static Supplier<Result<ClusterRegistry>> registryLoader = ClusterRegistry::load;
    static Function<String, Path> apiKeyPathResolver = ClusterTargetMixin::defaultApiKeyPath;

    @CommandLine.Option(names = "--cluster", converter = NonBlankTarget.class, description = "Override active cluster — target named cluster instead (CLI > active-context)")
    private String clusterName;

    /// The command that mixes this in; absent when the mixin is used without picocli.
    @CommandLine.Spec(CommandLine.Spec.Target.MIXEE)
    private CommandSpec mixee;

    @Contract
    void setClusterName(String value) {
        this.clusterName = value;
    }

    String clusterName() {
        return clusterName;
    }

    public Result<Unit> applyOverrides() {
        if (clusterName == null || clusterName.isBlank()) {
            return Result.unitResult();
        }

        if (!ClusterName.PATTERN.matcher(clusterName).matches()) {
            return new ClusterTargetError.InvalidClusterName(clusterName).result();
        }

        return TargetConflict.refuseSecondTarget(connectAddress(),
                                                 clusterName)
                             .flatMap(_ -> registryLoader.get()
                                                         .mapError(c -> new ClusterTargetError.RegistryUnavailable(c.message())))
                             .flatMap(this::resolveAndInstall);
    }

    /// The address `-c`/`--connect` gave the session, read from the CLI root. The one a REPL puts in front of each line
    /// is not it.
    private Option<String> connectAddress() {
        return option(mixee).flatMap(spec -> option(spec.root().userObject()))
                     .filter(AetherCli.class::isInstance)
                     .map(AetherCli.class::cast)
                     .flatMap(AetherCli::connectAddress);
    }

    boolean isOverrideAcceptable() {
        if (clusterName == null || clusterName.isBlank()) {
            return true;
        }

        return ClusterName.PATTERN.matcher(clusterName).matches();
    }

    private Result<Unit> resolveAndInstall(ClusterRegistry registry) {
        return findEntry(registry, clusterName).flatMap(this::installOverrides);
    }

    private static Result<ClusterRegistry.ClusterEntry> findEntry(ClusterRegistry registry, String name) {
        return registry.entries()
                       .stream()
                       .filter(e -> e.name()
                                     .equals(name))
                       .findFirst()
                       .map(Result::success)
                       .orElseGet(() -> new ClusterTargetError.UnknownCluster(name).result());
    }

    /// Nothing is installed unless both halves resolve: a command refused for its key must not leave the
    /// endpoint behind for the next one (the REPL keeps these overrides between lines).
    private Result<Unit> installOverrides(ClusterRegistry.ClusterEntry entry) {
        return endpointOf(entry).flatMap(endpoint -> installApiKey(entry).onSuccess(_ -> ClusterHttpClient.setEndpointOverride(endpoint)));
    }

    /// A blank `endpoint` used to return early and leave whatever `main` installed — the active
    /// context — in force, so `--cluster legacy` silently dialled another cluster (#584 review).
    private static Result<String> endpointOf(ClusterRegistry.ClusterEntry entry) {
        if (entry.endpoint() == null || entry.endpoint().isBlank()) {
            return new ClusterTargetError.BlankEndpoint(entry.name()).result();
        }

        return success(entry.endpoint());
    }

    /// Installs the entry's own key ([#apiKeyOf]) as the override. A broken key file fails, unless the operator
    /// supplied a key explicitly (`--api-key` / `AETHER_API_KEY`), which is then used instead of the file.
    static Result<Unit> installApiKey(ClusterRegistry.ClusterEntry entry) {
        return apiKeyOf(entry).fold(ClusterTargetMixin::useExplicitKey, ClusterTargetMixin::useEntryKey);
    }

    private static Result<Unit> useExplicitKey(Cause brokenKeyFile) {
        return ClusterHttpClient.explicitApiKey()
                                .or(brokenKeyFile::result)
                                .onSuccess(ClusterHttpClient::setApiKeyOverride)
                                .map(_ -> Unit.unit());
    }

    private static Result<Unit> useEntryKey(Option<ApiKey> key) {
        key.onPresent(ClusterHttpClient::setApiKeyOverride);

        return Result.unitResult();
    }

    /// #2133 — THE key of a registered cluster, for every path that dials that cluster: `--cluster X`,
    /// `cluster destroy --cluster X`, and the active context behind a plain `aether status` /
    /// `aether cluster topology`. The saved `~/.aether/clusters/<name>/api-key` comes first, then the env
    /// var the entry records in `api_key_env`.
    ///
    /// The file is first because it is what `cluster bootstrap` and `cluster rotate-key` write: a fresh
    /// shell after bootstrap has no `AETHER_<NAME>_API_KEY` exported, and after a rotation an exported
    /// one holds the revoked key. Before #2133 only `--cluster` read the file, so the plain commands sent
    /// no key at all and the operator got a bare 401.
    ///
    /// #2745 — only an ABSENT file falls back to `api_key_env`. A file that is there but empty, unreadable or
    /// not a key is a failure, so no caller can send a stale env key, or no key, in its place.
    ///
    /// The name is parsed as a [ClusterName] before it becomes a path segment, so a hand-edited registry
    /// section name cannot point the read outside `~/.aether/clusters/`. Whether this key may travel at
    /// all is the caller's decision: it belongs only to this entry's own endpoint (#584).
    public static Result<Option<ApiKey>> apiKeyOf(ClusterRegistry.ClusterEntry entry) {
        return ClusterName.clusterName(entry.name()).fold(_ -> recordedApiKey(entry),
                                                          name -> savedOrRecordedApiKey(name, entry));
    }

    private static Result<Option<ApiKey>> savedOrRecordedApiKey(ClusterName name, ClusterRegistry.ClusterEntry entry) {
        return readApiKeyFile(name.value()).flatMap(saved -> saved.fold(() -> recordedApiKey(entry),
                                                                        key -> success(some(key))));
    }

    private static Result<Option<ApiKey>> recordedApiKey(ClusterRegistry.ClusterEntry entry) {
        return entry.apiKeyEnv()
                    .flatMap(ClusterTargetMixin::apiKeyFromVariable)
                    .fold(() -> success(none()),
                          key -> key.map(Option::some));
    }

    private static Option<Result<ApiKey>> apiKeyFromVariable(String name) {
        return CliEnvironment.variable(name)
                             .filter(value -> !value.isBlank())
                             .map(value -> ApiKey.apiKey(name, value));
    }

    /// `notExists` is true only when the file system can tell there is nothing at the path: a file it may not
    /// look at, or a link to nowhere, goes on to the read and fails there.
    static Result<Option<ApiKey>> readApiKeyFile(String name) {
        var path = apiKeyPathResolver.apply(name);

        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return success(none());
        }

        return Result.lift(e -> readFailed(path, e),
                           () -> Files.readString(path).trim())
                     .flatMap(content -> ensureUsableKey(path, content));
    }

    private static Cause readFailed(Path path, Throwable failure) {
        var file = path.toString();

        return switch (failure) {
            case AccessDeniedException _ -> new ClusterTargetError.ApiKeyReadFailed(file, "permission denied");
            case NoSuchFileException _ -> new ClusterTargetError.ApiKeyReadFailed(file, "the link target does not exist");
            case CharacterCodingException _ -> new ClusterTargetError.ApiKeyReadFailed(file, "it is not UTF-8 text");
            default -> new ClusterTargetError.ApiKeyReadFailed(file, failure.getMessage());
        };
    }

    private static Result<Option<ApiKey>> ensureUsableKey(Path path, String content) {
        if (content.isBlank()) {
            return new ClusterTargetError.ApiKeyEmpty(path.toString()).result();
        }

        return ApiKey.apiKey(content,
                             new ClusterTargetError.ApiKeyMalformed(path.toString()))
                     .map(Option::some);
    }

    private static Path defaultApiKeyPath(String name) {
        return CliEnvironment.underHome(".aether", "clusters", name, API_KEY_FILE_NAME);
    }

    public sealed interface ClusterTargetError extends Cause {
        String REMEDY = " Repair the file, or delete it to use the cluster's api_key_env.";

        record InvalidClusterName(String value) implements ClusterTargetError {
            @Override
            public String message() {
                return "Invalid --cluster value: '" + value + "': must match ^[a-z]([a-z0-9-]{0,61}[a-z0-9])?$";
            }
        }

        record BlankEndpoint(String name) implements ClusterTargetError {
            @Override
            public String message() {
                return "Cluster '" + name
                     + "' is registered without an endpoint; fix its entry in ~/.aether/clusters.toml or pass --connect";
            }
        }

        record UnknownCluster(String name) implements ClusterTargetError {
            @Override
            public String message() {
                return "Cluster '" + name
                     + "' not found in registry. Run 'aether cluster list' to see registered clusters.";
            }
        }

        record RegistryUnavailable(String detail) implements ClusterTargetError {
            @Override
            public String message() {
                return "Cannot read cluster registry: " + detail;
            }

            @Override
            public String clientMessage() {
                return "Cannot read the cluster registry";
            }
        }

        record ApiKeyEmpty(String path) implements ClusterTargetError {
            @Override
            public String message() {
                return "API key file " + path + " is empty." + REMEDY;
            }
        }

        record ApiKeyReadFailed(String path, String reason) implements ClusterTargetError {
            @Override
            public String message() {
                return "API key file " + path + " cannot be read: " + reason + "." + REMEDY;
            }
        }

        record ApiKeyMalformed(String path) implements ClusterTargetError {
            @Override
            public String message() {
                return "API key file " + path + " does not hold a single-line key." + REMEDY;
            }
        }
    }
}
