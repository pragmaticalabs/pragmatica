// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.cli.cluster;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.environment.SecretsProvider;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pragmatica.lang.Option.some;

class ConfigReferenceResolverTest {

    @Nested
    class HappyPath {
        @Test
        void resolveAll_envReference_resolvesFromEnvironment() {
            var input = "home = \"${env:HOME}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> {
                                       assertFalse(result.contains("${env:HOME}"));
                                       assertTrue(result.contains(System.getenv("HOME")));
                                   });
        }

        @Test
        void resolveAll_noReferences_passesThrough() {
            var input = "name = \"plain-value\"\nport = 8080";
            ConfigReferenceResolver.resolveAll(input)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> assertEquals(input, result));
        }

        @Test
        void resolveAll_multipleEnvReferences_resolvesBoth() {
            var home = System.getenv("HOME");
            var input = "first = \"${env:HOME}\"\nsecond = \"${env:HOME}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> {
                                       assertTrue(result.contains("first = \"" + home + "\""));
                                       assertTrue(result.contains("second = \"" + home + "\""));
                                   });
        }

        @Test
        void resolveAll_mixedReferencesInOneValue_resolvesBoth() {
            var home = System.getenv("HOME");
            var input = "value = \"${env:HOME}:${env:HOME}/bin\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> assertEquals("value = \"" + home + ":" + home + "/bin\"", result));
        }

        @Test
        void resolveAll_unknownPattern_leftAsIs() {
            var input = "value = \"${unknown:something}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> assertEquals(input, result));
        }
    }

    @Nested
    class SecretsResolution {
        @Test
        void resolveAll_secretsReference_resolvesViaAetherPrefix() {
            // This test verifies the env var name conversion: secrets:cluster-secret -> AETHER_CLUSTER_SECRET
            var input = "secret = \"${secrets:cluster-secret}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onSuccess(_ -> {
                                       // If it succeeds, AETHER_CLUSTER_SECRET is set in the env -- fine
                                   })
                                   .onFailure(cause -> assertTrue(cause.message().contains("AETHER_CLUSTER_SECRET")));
        }
    }

    @Nested
    class SecretsProviderDispatch {
        @Test
        void resolveAll_secretsWithProvider_resolvesViaProvider() {
            SecretsProvider provider = path -> Promise.success("resolved-" + path);
            var input = "secret = \"${secrets:db-password}\"";
            ConfigReferenceResolver.resolveAll(input, some(provider))
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> assertEquals("secret = \"resolved-db-password\"", result));
        }

        @Test
        void resolveAll_secretsWithFailingProvider_fallsToError() {
            SecretsProvider provider = path -> new org.pragmatica.aether.environment.EnvironmentError
                .SecretResolutionFailed(path, new IllegalStateException("vault down")).promise();
            var input = "secret = \"${secrets:db-password}\"";
            ConfigReferenceResolver.resolveAll(input, some(provider))
                                   .onSuccess(_ -> Assertions.fail("Expected failure"))
                                   .onFailure(cause -> assertTrue(cause.message().contains("AETHER_DB_PASSWORD")));
        }

        @Test
        void resolveAll_envRefWithProvider_stillResolvesFromEnv() {
            SecretsProvider provider = path -> Promise.success("should-not-be-called");
            var input = "home = \"${env:HOME}\"";
            ConfigReferenceResolver.resolveAll(input, some(provider))
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(result -> {
                                       assertFalse(result.contains("${env:HOME}"));
                                       assertTrue(result.contains(System.getenv("HOME")));
                                   });
        }

        @Test
        void resolveAll_noProvider_delegatesToEnvVarOnly() {
            var input = "secret = \"${secrets:nonexistent-secret-xyz}\"";
            ConfigReferenceResolver.resolveAll(input, Option.empty())
                                   .onSuccess(_ -> Assertions.fail("Expected failure"))
                                   .onFailure(cause -> assertTrue(cause.message().contains("AETHER_NONEXISTENT_SECRET_XYZ")));
        }
    }

    @Nested
    class FailureCases {
        @Test
        void resolveAll_missingEnvVar_failureWithVarName() {
            var input = "value = \"${env:DEFINITELY_NOT_A_REAL_ENV_VAR_XYZ_12345}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onSuccess(_ -> Assertions.fail("Expected failure"))
                                   .onFailure(cause -> assertTrue(cause.message()
                                                                       .contains("DEFINITELY_NOT_A_REAL_ENV_VAR_XYZ_12345")));
        }

        @Test
        void resolveAll_multipleMissing_reportsAll() {
            var input = "a = \"${env:MISSING_VAR_AAA}\"\nb = \"${env:MISSING_VAR_BBB}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onSuccess(_ -> Assertions.fail("Expected failure"))
                                   .onFailure(cause -> {
                                       assertTrue(cause.message().contains("MISSING_VAR_AAA"));
                                       assertTrue(cause.message().contains("MISSING_VAR_BBB"));
                                   });
        }

        @Test
        void resolveAll_missingSecretsReference_reportsEnvVarName() {
            var input = "secret = \"${secrets:my-app-token}\"";
            ConfigReferenceResolver.resolveAll(input)
                                   .onSuccess(_ -> Assertions.fail("Expected failure"))
                                   .onFailure(cause -> assertTrue(cause.message().contains("AETHER_MY_APP_TOKEN")));
        }
    }

    /// #2066 — a PEM (or any value with a real newline or quote) substituted into a TOML basic string cannot be parsed
    /// later; the refusal comes here, naming the reference and the TOML key, and teaching the `\n`-escaped form.
    @Nested
    class MultiLineValues {
        private static final String RAW_PEM = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkq\n-----END PRIVATE KEY-----";
        private static final String ESCAPED_PEM = "-----BEGIN PRIVATE KEY-----\\nMIIEvQIBADANBgkq\\n-----END PRIVATE KEY-----";
        private static final String INPUT = "[cloud.credentials]\nprivate_key_pem = \"${secrets:gcp-pem}\"\n";

        @Test
        void resolveAll_valueWithRealNewline_isRefusedNamingTheKeyAndTheEscapedForm() {
            SecretsProvider provider = path -> Promise.success(RAW_PEM);

            ConfigReferenceResolver.resolveAll(INPUT, some(provider))
                                   .onSuccess(_ -> Assertions.fail("Expected a refusal: a real newline cannot sit in a TOML basic string"))
                                   .onFailure(cause -> {
                                       assertTrue(cause.message().contains("private_key_pem"), cause.message());
                                       assertTrue(cause.message().contains("${secrets:gcp-pem}"), cause.message());
                                       assertTrue(cause.message().contains("\\n"), cause.message());
                                   });
        }

        @Test
        void resolveAll_valueWithQuote_isRefusedNamingTheKey() {
            SecretsProvider provider = path -> Promise.success("abc\"def");

            ConfigReferenceResolver.resolveAll(INPUT, some(provider))
                                   .onSuccess(_ -> Assertions.fail("Expected a refusal: a quote ends the TOML string early"))
                                   .onFailure(cause -> assertTrue(cause.message().contains("private_key_pem"), cause.message()));
        }

        @Test
        void resolveAll_backslashNEscapedValue_isAcceptedAndParsesToTheMultiLineKey() {
            SecretsProvider provider = path -> Promise.success(ESCAPED_PEM);

            ConfigReferenceResolver.resolveAll(INPUT, some(provider))
                                   .onFailureRun(Assertions::fail)
                                   .flatMap(TomlParser::parse)
                                   .onFailureRun(Assertions::fail)
                                   .onSuccess(doc -> assertEquals(RAW_PEM, doc.getString("cloud.credentials", "private_key_pem").or("")));
        }
    }
}
