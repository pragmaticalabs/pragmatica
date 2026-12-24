// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.option;


/// The `[cloud.credentials]` keys each provider's `*EnvironmentIntegrationFactory.validateCredentials`
/// requires, and the one derivation of a source's credential map from its definition (#2059).
///
/// The factories are the source of truth for [#requiredKeys]: a key listed here that a factory does not
/// read is dead weight, and a key a factory reads that is missing here reaches boot as a fail-closed
/// refusal (#2058) instead of a compose-time error that names it. `CloudCredentialSchemaTest` pins the
/// lists against the real factories.
///
/// A source supplies provider-specific keys in `[source.<name>.node_config.cloud.credentials]`; the
/// source's `region` / `zone` fill `region` (aws), `zone` (gcp, never inferred from `zones`: a zone is chosen) and `location` (azure). The scalar
/// `credentials` field is one value, so it can only be the hetzner `api_token`.
public interface CloudCredentialSchema {
    static List<String> requiredKeys(String provider) {
        return switch (provider) {
            case "hetzner" -> List.of("api_token");
            case "aws" -> List.of("access_key_id", "secret_access_key", "region");
            case "gcp" -> List.of("project_id", "service_account_email", "private_key_pem", "zone");
            case "azure" -> List.of("tenant_id",
                                    "client_id",
                                    "client_secret",
                                    "subscription_id",
                                    "resource_group",
                                    "location");
            default -> List.of();
        };
    }

    /// The credential map a node of `source` is configured with: the operator's
    /// `node_config` `[cloud.credentials]`, overlaid with the scalar `credentials` and the source location.
    static Map<String, String> credentials(SourceProfile source, String provider) {
        var credentials = new HashMap<String, String>(nodeConfigCredentials(source));

        if (provider.equals("hetzner")) {
            source.credentials()
                  .filter(value -> !value.isBlank())
                  .onPresent(value -> credentials.put("api_token", value));
        }

        applyLocation(credentials, source, provider);

        return Map.copyOf(credentials);
    }

    /// Refuses a cloud source whose `node_config` names a different location than the source itself (#2066), or whose
    /// credential map lacks a key its provider's factory requires, naming each.
    static Result<SourceProfile> validate(SourceProfile source) {
        return source.type() == SourceType.CLOUD
               ? source.provider()
                       .map(provider -> check(source,
                                              provider.value()))
                       .or(Result.success(source))
               : Result.success(source);
    }

    private static Result<SourceProfile> check(SourceProfile source, String provider) {
        return locationConflict(source, provider).<Result<SourceProfile>> map(ClusterConfigError::result)
                               .or(() -> checkRequired(source, provider));
    }

    private static Result<SourceProfile> checkRequired(SourceProfile source, String provider) {
        var credentials = credentials(source, provider);
        var missing = requiredKeys(provider).stream()
                                  .filter(key -> credentials.getOrDefault(key, "")
                                                            .isBlank())
                                  .toList();

        return missing.isEmpty()
               ? Result.success(source)
               : new ClusterConfigError.CredentialsIncomplete(source.name().value(),
                                                              provider,
                                                              missing).result();
    }

    private static Option<ClusterConfigError> locationConflict(SourceProfile source, String provider) {
        return sourceLocation(source, provider).flatMap(location -> conflictWith(source, provider, location));
    }

    private static Option<ClusterConfigError> conflictWith(SourceProfile source,
                                                           String provider,
                                                           Map.Entry<String, String> location) {
        return option(nodeConfigCredentials(source).get(location.getKey())).filter(value -> !value.isBlank() && !value.equals(location.getValue()))
                     .<ClusterConfigError> map(value -> new ClusterConfigError.CredentialLocationConflict(source.name()
                                                                                                                .value(),
                                                                                                          provider,
                                                                                                          location.getKey(),
                                                                                                          value,
                                                                                                          location.getValue()));
    }

    private static Map<String, String> nodeConfigCredentials(SourceProfile source) {
        return source.nodeConfig()
                     .map(config -> config.getSection("cloud.credentials"))
                     .or(Map.of());
    }

    /// The credential key a provider reads its location from, with the source's own value for it.
    private static Option<Map.Entry<String, String>> sourceLocation(SourceProfile source, String provider) {
        return switch (provider) {
            case "aws" -> source.region().map(value -> Map.entry("region", value));
            case "gcp" -> source.zone().map(value -> Map.entry("zone", value));
            case "azure" -> source.region().map(value -> Map.entry("location", value));
            default -> Option.empty();
        };
    }

    /// Fills the location: [#validate] has already refused a node_config value that disagrees, so this only adds it.
    private static void applyLocation(Map<String, String> credentials, SourceProfile source, String provider) {
        sourceLocation(source, provider).onPresent(location -> credentials.put(location.getKey(), location.getValue()));
    }
}
