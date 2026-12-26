// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


public interface SecretsProvider {
    Promise<String> resolveSecret(String secretPath);

    default Promise<SecretValue> resolveSecretWithMetadata(String secretPath) {
        return resolveSecret(secretPath).map(value -> new SecretValue(value, Option.empty(), Option.empty()));
    }

    /// Resolves every path, or fails naming each one that could not be resolved; a partial map is never returned.
    default Promise<Map<String, String>> resolveSecrets(List<String> secretPaths) {
        var futures = secretPaths.stream()
                                 .map(path -> resolveSecret(path).map(value -> Map.entry(path, value))
                                                           .mapError(cause -> namingTheSecret(path, cause)))
                                 .toList();

        return Promise.allOf(futures)
                      .flatMap(results -> Result.allOf(results).async())
                      .map(SecretsProvider::collectEntries);
    }

    default Promise<Unit> watchRotation(String secretPath, SecretRotationCallback callback) {
        return Promise.success(Unit.unit());
    }

    private static Cause namingTheSecret(String secretPath, Cause cause) {
        return cause instanceof EnvironmentError.SecretResolutionFailed
               ? cause
               : EnvironmentError.secretResolutionFailed(secretPath, new IllegalStateException(cause.message()));
    }

    private static Map<String, String> collectEntries(List<Map.Entry<String, String>> entries) {
        var map = new HashMap<String, String>();

        entries.forEach(entry -> map.put(entry.getKey(), entry.getValue()));

        return Map.copyOf(map);
    }
}
