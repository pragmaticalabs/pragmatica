// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.http.upload.UploadIngestError;
import org.pragmatica.aether.slice.RateGuardError;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.routing.ParameterError;
import org.pragmatica.http.routing.VersionSelectionError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1, condition 2): the GOLDEN table of derived problem `type` URNs for every Cause type
/// the HTTP runtimes answer from a sealed `*Error` hierarchy, so a rename of the prefix (the GA rename) or of a type shows
/// as a golden diff accepted on purpose.
///
/// The derivation has landed: `derivedTypes_matchTheGoldenTable` pins every row (the about:blank tripwire is deleted). The
/// expected URNs below follow the ruled shape `<prefix><root-sealed-name>.<leaf>` in kebab-case; the kebab rules and the
/// enum-constant rule are GUESSES (see ProblemTypeNamingGoldenTest in http-types).
///
/// Coverage: this table is the seed, not the whole set. It holds the causes whose answers the runtimes build today;
/// the fix lane completes it from the full list in the report (ClusterConfigError variants, UploadIngestError variants,
/// InvocationAdmission.Error, deployment and slice errors that reach `ManagementStatus`).
class ProblemTypeGoldenTest {
    private static final String P = "urn:pragmatica:problem:";

    private record Row(Cause cause, String urn) {}

    private static List<Row> table() {
        return List.of(new Row(new SecurityError.MissingCredentials("m"), P + "security-error.missing-credentials"),
                       new Row(new SecurityError.InvalidCredentials("m"), P + "security-error.invalid-credentials"),
                       new Row(new SecurityError.AccessDenied("m"), P + "security-error.access-denied"),
                       new Row(new SecurityError.TokenExpired("m"), P + "security-error.token-expired"),
                       new Row(new SecurityError.TokenNotYetValid("m"), P + "security-error.token-not-yet-valid"),
                       new Row(new SecurityError.SignatureInvalid("m"), P + "security-error.signature-invalid"),
                       new Row(new SecurityError.IssuerMismatch("m"), P + "security-error.issuer-mismatch"),
                       new Row(new SecurityError.AudienceMismatch("m"), P + "security-error.audience-mismatch"),
                       new Row(new SecurityError.KeyNotFound("m"), P + "security-error.key-not-found"),
                       new Row(new SecurityError.JwksFetchFailed("m"), P + "security-error.jwks-fetch-failed"),
                       new Row(new SecurityError.InsufficientRole("m"), P + "security-error.insufficient-role"),
                       new Row(new ParameterError.MissingParameter("id"), P + "parameter-error.missing-parameter"),
                       new Row(new ParameterError.InvalidParameter("d"), P + "parameter-error.invalid-parameter"),
                       new Row(new ParameterError.PathMismatch("a", "b"), P + "parameter-error.path-mismatch"),
                       new Row(new VersionSelectionError.UnknownVersion(3), P + "version-selection-error.unknown-version"),
                       new Row(new VersionSelectionError.MissingVersionHeader("API-Version"),
                               P + "version-selection-error.missing-version-header"),
                       new Row(new RateGuardError.LimitExceeded(1, 2, 3, 4), P + "rate-guard-error.limit-exceeded"),
                       new Row(new UploadIngestError.LimitExceeded("size", 1L), P + "upload-ingest-error.limit-exceeded"),
                       new Row(new UploadIngestError.UploadUnavailable("o"), P + "upload-ingest-error.upload-unavailable"),
                       // GUESS: an enum's constants share their enum's type, the constant is not part of the URN.
                       new Row(UploadIngestError.Malformed.NO_BOUNDARY, P + "upload-ingest-error.malformed"),
                       new Row(new ClusterConfigError.InvalidClusterName("x"), P + "cluster-config-error.invalid-cluster-name"),
                       new Row(new ClusterConfigError.InvalidCoreCount(1), P + "cluster-config-error.invalid-core-count"));
    }

    /// Ruling condition (3): untyped and unexpected causes stay `about:blank` under the derivation too.
    private static List<Cause> untyped() {
        return List.of(Causes.cause("plain"), Causes.fromThrowable(new IllegalStateException("boom")));
    }

    /// The golden: what the one derivation function answers for every row (#2791 part 2).
    @Test
    void derivedTypes_matchTheGoldenTable() {
        for (var row : table()) {
            assertThat(ProblemDetail.fromCause(row.cause(), "/x", "req").type())
                .as(row.cause().getClass().getName())
                .isEqualTo(row.urn());
        }
    }

    /// Untyped and unexpected causes stay about:blank (ruling condition 3).
    @Test
    void untypedCauses_stayAboutBlank() {
        for (var cause : untyped()) {
            assertThat(ProblemDetail.fromCause(cause, "/x", "req").type()).isEqualTo("about:blank");
        }
    }
}
