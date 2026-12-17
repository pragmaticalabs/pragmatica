// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.launcher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AuthSchemes;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.JwtKeyMode;
import org.pragmatica.aether.config.JwtSecret;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.HttpAuthenticator;
import org.pragmatica.aether.http.security.JwtSigners;
import org.pragmatica.aether.resource.token.JwtClaims;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3800 E3/E4, Terra runtime (RULING C-3800-1): a plan loaded from a deployment directory starts the application; the
/// slice provisions its JwtSigner through the plan's resource provider exactly as generated code does.
///
/// E4: the plan stamps the signing extension from the SAME JwtConfig its authenticator is built from (the one
/// `LaunchHttp.authenticator()` uses); the paired test changes only the security mode (no JWT authenticator), so the
/// stamp is absent and provision refuses. E3: the slice's token verifies with that authenticator; a token signed with
/// any other secret is refused.
class TerraJwtSignerStampingTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_SECRET = "another-0123456789abcdef0123456789";
    private static final String BLUEPRINT = "[[slices]]\nartifact = \"test:jwt:1\"\n";

    @TempDir
    Path directory;

    @BeforeEach
    void environmentCarriesNoTerraSecret() {
        assumeTrue(System.getenv("TERRA_JWT__SECRET") == null, "the test supplies jwt.secret itself");
        assumeTrue(System.getenv().keySet().stream().noneMatch(name -> name.startsWith("TERRA_API_KEYS__")), "the test supplies the api_keys itself");
    }

    private void write(String terraToml) throws Exception {
        Files.writeString(directory.resolve("blueprint.toml"), BLUEPRINT);
        Files.writeString(directory.resolve("terra.toml"), terraToml);
    }

    private static String jwtToml(String secret) {
        return "[http]\nsecurity_mode = \"jwt\"\n[jwt]\nalgorithm = \"HS256\"\nsecret = \"" + secret + "\"\n";
    }

    private HttpAuthenticator runtimeAuthenticator() {
        var deployment = TerraConfiguration.deployment(directory).unwrap();
        var settings = TerraConfiguration.host(directory, deployment).unwrap();

        return LaunchHttp.launchHttp(directory, settings).unwrap().authenticator().apply();
    }

    private static boolean accepts(HttpAuthenticator authenticator, String token) {
        var request = HttpRequestContext.httpRequestContext("/", "GET", Map.of(), Map.of("Authorization", List.of("Bearer " + token)), "test");

        return authenticator.validate(request, SecurityPolicy.bearerTokenRequired()).isSuccess();
    }

    private static String token(JwtSigner signer) {
        return signer.sign(JwtClaims.jwtClaims("svc-9", Duration.ofMinutes(5), Map.of()).unwrap()).unwrap();
    }

    private Result<JwtSigner> sliceSigner() {
        return TerraLaunchPlan.load(directory).await(timeSpan(10).seconds()).unwrap()
                              .startApplication().await(timeSpan(15).seconds())
                              .flatMap(app -> app.slice(JwtSliceFixture.Slice.class).map(JwtSliceFixture.Slice::signer));
    }

    @Test
    void jwtPlan_stampsTheSigningExtension_andTheSlicesTokenVerifiesWithTheRuntimeAuthenticator() throws Exception {
        write(jwtToml(SECRET));

        var signer = sliceSigner().fold(cause -> fail("E4: the plan must stamp the signing extension from its JwtConfig; the slice got: " + cause.message()),
                                        provisioned -> provisioned);

        assertThat(accepts(runtimeAuthenticator(), token(signer))).as("E3: own token verifies with the runtime authenticator").isTrue();
    }

    @Test
    void tokenSignedWithAnotherSecret_isRefusedByTheRuntimeAuthenticator() throws Exception {
        write(jwtToml(SECRET));

        var otherConfig = JwtConfig.jwtConfig("", Option.empty(), Option.empty(), "role", 3600, 30,
                                                                           AuthSchemes.DEFAULT, JwtKeyMode.HS256,
                                                                           Option.some(JwtSecret.jwtSecret(OTHER_SECRET).unwrap()))
                                                           .unwrap();
        var foreign = token(JwtSigners.jwtSigner(otherConfig).unwrap());

        assertThat(accepts(runtimeAuthenticator(), foreign)).as("control: the verifier refuses a token signed with another secret").isFalse();
    }

    @Test
    void planWithoutJwtAuthenticator_stampsNothing_provisionRefusesNamingTheSigningRefusal() throws Exception {
        write("[http]\nsecurity_mode = \"none\"\n");

        sliceSigner().onSuccess(_ -> fail("E2/E4: no JWT authenticator, no stamp: provision must refuse"))
                     .onFailure(cause -> assertThat(cause.message()).as("the refusal names signing").contains("sign"));
    }
}
