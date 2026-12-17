// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.http.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.http.handler.security.Principal;
import org.pragmatica.aether.http.handler.security.Role;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class JwtSecurityValidatorTest {
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private static final String TEST_KID = "test-key-1";
    private static final String TEST_ISSUER = "https://auth.example.com";
    private static final String TEST_AUDIENCE = "my-api";
    private static final String TEST_SUBJECT = "user-123";

    private KeyPair rsaKeyPair;
    private JwtSecurityValidator validator;
    private JwtSecurityValidator validatorWithIssuer;
    private JwtSecurityValidator validatorWithAudience;

    @BeforeEach
    void setUp() throws Exception {
        var kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        rsaKeyPair = kpg.generateKeyPair();

        var keyStore = testKeyStore(rsaKeyPair.getPublic());

        var baseConfig = JwtConfig.jwtConfig("https://auth.example.com/.well-known/jwks.json").unwrap();
        validator = new JwtSecurityValidator(baseConfig, keyStore);

        var issuerConfig = JwtConfig.jwtConfig("https://auth.example.com/.well-known/jwks.json",
                                                Option.some(TEST_ISSUER),
                                                Option.empty(),
                                                "role",
                                                3600).unwrap();
        validatorWithIssuer = new JwtSecurityValidator(issuerConfig, keyStore);

        var audienceConfig = JwtConfig.jwtConfig("https://auth.example.com/.well-known/jwks.json",
                                                  Option.empty(),
                                                  Option.some(TEST_AUDIENCE),
                                                  "role",
                                                  3600).unwrap();
        validatorWithAudience = new JwtSecurityValidator(audienceConfig, keyStore);
    }

    @Nested
    class ValidationTests {
        @Test
        void validate_succeeds_forValidRs256Token() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "ADMIN"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> {
                         assertThat(ctx.isAuthenticated()).isTrue();
                         assertThat(ctx.principal().isUser()).isTrue();
                         assertThat(ctx.principal().value()).isEqualTo("user:" + TEST_SUBJECT);
                     });
        }

        @Test
        void validate_extractsClaims_fromPayload() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "custom", "value123"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> {
                         assertThat(ctx.claim("sub")).isEqualTo(TEST_SUBJECT);
                         assertThat(ctx.claim("custom")).isEqualTo("value123");
                     });
        }

        @Test
        void validate_allowsAnonymous_forPublicRoute() {
            validator.validate(requestWithoutToken(), SecurityPolicy.publicRoute())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.isAuthenticated()).isFalse());
        }
    }

    @Nested
    class TokenExpirationTests {
        @Test
        void validate_rejects_expiredToken() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", pastExp()));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> {
                         assertThat(cause).isInstanceOf(SecurityError.TokenExpired.class);
                         assertThat(cause.message()).contains("expired");
                     });
        }
    }

    @Nested
    class IssuerValidationTests {
        @Test
        void validate_rejects_wrongIssuer() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "iss", "https://wrong-issuer.com"));

            validatorWithIssuer.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                               .onSuccess(ctx -> fail("Expected failure"))
                               .onFailure(cause -> {
                                   assertThat(cause).isInstanceOf(SecurityError.IssuerMismatch.class);
                                   assertThat(cause.message()).contains("mismatch");
                               });
        }

        @Test
        void validate_accepts_correctIssuer() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "iss", TEST_ISSUER));

            validatorWithIssuer.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                               .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                               .onSuccess(ctx -> assertThat(ctx.isAuthenticated()).isTrue());
        }
    }

    @Nested
    class AudienceValidationTests {
        @Test
        void validate_rejects_wrongAudience() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "aud", "wrong-audience"));

            validatorWithAudience.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                                 .onSuccess(ctx -> fail("Expected failure"))
                                 .onFailure(cause -> {
                                     assertThat(cause).isInstanceOf(SecurityError.AudienceMismatch.class);
                                     assertThat(cause.message()).contains("mismatch");
                                 });
        }

        @Test
        void validate_accepts_correctAudience() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "aud", TEST_AUDIENCE));

            validatorWithAudience.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                                 .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                                 .onSuccess(ctx -> assertThat(ctx.isAuthenticated()).isTrue());
        }
    }

    @Nested
    class MissingHeaderTests {
        @Test
        void validate_rejects_missingAuthorizationHeader() {
            validator.validate(requestWithoutToken(), SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> {
                         assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class);
                         assertThat(cause.message()).isEqualTo("JWT token is missing");
                     });
        }
    }

    /// Only the first Authorization value is the credential. A Bearer token in a later value must not be promoted, and an
    /// empty value list must not shadow a usable header spelled with another case.
    @Nested
    class MultiValueAuthorizationTests {
        @Test
        void validate_rejects_bearerInSecondValue_caseInsensitiveHeader() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp(), "role", "ADMIN"));
            var request = HttpRequestContext.httpRequestContext("/test",
                                                                "GET",
                                                                Map.of(),
                                                                Map.of("authorization", List.of("Basic abc", "Bearer " + token)),
                                                                new byte[0],
                                                                "rid");

            validator.validate(request, SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("second Authorization value was accepted"));
        }

        @Test
        void validate_rejects_bearerInSecondValue_caseSensitiveHeader() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp(), "role", "ADMIN"));
            var request = HttpRequestContext.httpRequestContext("/test",
                                                                "GET",
                                                                Map.of(),
                                                                Map.of("Authorization", List.of("Basic abc", "Bearer " + token)),
                                                                new byte[0],
                                                                "rid");

            validator.validate(request, SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("second Authorization value was accepted"));
        }

        @Test
        void validate_succeeds_emptyListThenBearerUnderAnotherCase() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp(), "role", "ADMIN"));
            var headers = new LinkedHashMap<String, List<String>>();
            headers.put("authorization", List.of());
            headers.put("AUTHORIZATION", List.of("Bearer " + token));
            var request = HttpRequestContext.httpRequestContext("/test", "GET", Map.of(), headers, new byte[0], "rid");

            validator.validate(request, SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("expected success: " + cause.message()));
        }
    }

    @Nested
    class MalformedTokenTests {
        @Test
        void validate_rejects_malformedToken_notThreeParts() {
            var request = requestWithToken("not.a.valid.jwt.token");

            validator.validate(request, SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.InvalidCredentials.class));
        }

        @Test
        void validate_rejects_malformedToken_twoParts() {
            var request = requestWithToken("header.payload");

            validator.validate(request, SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.InvalidCredentials.class));
        }
    }

    @Nested
    class SignatureValidationTests {
        @Test
        void validate_rejects_invalidSignature() throws Exception {
            // Build a token with a different key
            var otherKpg = KeyPairGenerator.getInstance("RSA");
            otherKpg.initialize(2048);
            var otherKeyPair = otherKpg.generateKeyPair();

            var header = BASE64URL.encodeToString(
                ("{\"alg\":\"RS256\",\"kid\":\"" + TEST_KID + "\"}").getBytes(StandardCharsets.UTF_8));
            var payload = BASE64URL.encodeToString(
                ("{\"sub\":\"" + TEST_SUBJECT + "\",\"exp\":" + futureExp() + "}").getBytes(StandardCharsets.UTF_8));
            var signedContent = header + "." + payload;

            // Sign with the OTHER key (not the one in our key store)
            var sig = Signature.getInstance("SHA256withRSA");
            sig.initSign(otherKeyPair.getPrivate());
            sig.update(signedContent.getBytes(StandardCharsets.US_ASCII));
            var signature = BASE64URL.encodeToString(sig.sign());

            var token = signedContent + "." + signature;

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.SignatureInvalid.class));
        }
    }

    @Nested
    class RoleExtractionTests {
        @Test
        void validate_extractsAdminRole_fromRoleClaim() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "ADMIN"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.authorizationRole()).isEqualTo(AuthorizationRole.ADMIN));
        }

        @Test
        void validate_extractsOperatorRole_fromRoleClaim() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "OPERATOR"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.authorizationRole()).isEqualTo(AuthorizationRole.OPERATOR));
        }

        @Test
        void validate_defaultsToViewer_whenRoleClaimMissing() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp()));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.authorizationRole()).isEqualTo(AuthorizationRole.VIEWER));
        }

        @Test
        void validate_defaultsToViewer_whenRoleClaimUnknown() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "SUPERUSER"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.authorizationRole()).isEqualTo(AuthorizationRole.VIEWER));
        }

        @Test
        void validate_extractsRoles_intoRoleSet() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "admin"));

            validator.validate(requestWithToken(token), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.hasRole(Role.ADMIN)).isTrue());
        }
    }

    @Nested
    class GrantMintingTests {
        @Test
        void authenticate_mintsGrant_forAdminToken() {
            assertThat(grantForRole(Option.some("ADMIN")).isPresent()).as("an ADMIN token mints").isTrue();
        }

        @Test
        void authenticate_mintsNone_forOperatorToken() {
            assertThat(grantForRole(Option.some("OPERATOR")).isPresent())
                .as("an OPERATOR token mints no grant: the mint reads the token's role, not the inner default")
                .isFalse();
        }

        @Test
        void authenticate_mintsNone_forTokenWithoutRoleClaim() {
            assertThat(grantForRole(Option.none()).isPresent()).as("a token defaulting to VIEWER mints no grant").isFalse();
        }

        @Test
        void authenticate_grantedBy_isTheTokenSubject() {
            assertThat(grantForRole(Option.some("ADMIN")).map(AdminGrant::grantedBy).map(Principal::value).or(""))
                .isEqualTo("user:" + TEST_SUBJECT);
        }

        private Option<AdminGrant> grantForRole(Option<String> role) {
            var claims = new LinkedHashMap<String, Object>(Map.of("sub", TEST_SUBJECT, "exp", futureExp()));

            role.onPresent(value -> claims.put("role", value));

            return validator.authenticate(requestWithToken(buildToken(claims)), SecurityPolicy.bearerTokenRequired())
                            .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                            .map(Authenticated::mintedGrant)
                            .or(Option.none());
        }
    }

    @Nested
    class PolicyVariantTests {
        @Test
        void validate_succeeds_forAuthenticatedPolicy_withValidToken() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "ADMIN"));

            validator.validate(requestWithToken(token), SecurityPolicy.authenticated())
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> {
                         assertThat(ctx.isAuthenticated()).isTrue();
                         assertThat(ctx.principal().isUser()).isTrue();
                     });
        }

        @Test
        void validate_fails_forAuthenticatedPolicy_withMissingToken() {
            validator.validate(requestWithoutToken(), SecurityPolicy.authenticated())
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
        }

        @Test
        void validate_succeeds_forRoleRequiredPolicy_withValidToken() {
            var token = buildToken(Map.of("sub", TEST_SUBJECT,
                                          "exp", futureExp(),
                                          "role", "ADMIN"));

            validator.validate(requestWithToken(token), SecurityPolicy.roleRequired("admin"))
                     .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.isAuthenticated()).isTrue());
        }

        @Test
        void validate_fails_forRoleRequiredPolicy_withMissingToken() {
            validator.validate(requestWithoutToken(), SecurityPolicy.roleRequired("admin"))
                     .onSuccess(ctx -> fail("Expected failure"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
        }

        @Test
        void validate_denies_forApiKeyRequiredPolicy_thisNodeCannotEnforceIt() {
            // #866 review G1, mirror image of the api-key validator's BEARER_TOKEN arm. This used to
            // return SUCCESS with an anonymous context and no credential inspected, so under
            // security_mode = "jwt" an operator override to "api_key" served the route to anyone
            // while the routes listing reported API_KEY. API_KEY is reachable only via an operator
            // override — routes.toml cannot declare it and globalSecurityPolicy() cannot produce it
            // under jwt mode.
            validator.validate(requestWithoutToken(), SecurityPolicy.apiKeyRequired())
                     .onSuccess(ctx -> fail("Expected failure — a policy this node cannot enforce must deny, not grant"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
        }

        @Test
        void validate_denies_forApiKeyRequiredPolicy_evenWithAValidTokenPresented() {
            // A valid bearer token is still not an API key, so presenting one must not satisfy an
            // API_KEY policy either.
            var token = buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp()));

            validator.validate(requestWithToken(token), SecurityPolicy.apiKeyRequired())
                     .onSuccess(ctx -> fail("Expected failure — a bearer token does not satisfy an API_KEY policy"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
        }

        @Test
        void validate_denies_forUnspecifiedPolicy() {
            // #763/#772 review: Unspecified is a codegen-only sentinel AppHttpServer resolves to a
            // concrete policy before dispatch — it should never reach a validator directly. Pre-fix,
            // the exhaustiveness-only `default` arm granted access unconditionally for it.
            var token = buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp()));

            validator.validate(requestWithToken(token), SecurityPolicy.unspecified())
                     .onSuccess(ctx -> fail("Expected failure — unresolved policy must deny, not grant"))
                     .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
        }
    }

    @Nested
    class CacheTests {
        @Test
        void validate_usesCache_forSecondCall() {
            var token1 = buildToken(Map.of("sub", "user-1", "exp", futureExp()));
            var token2 = buildToken(Map.of("sub", "user-2", "exp", futureExp()));

            validator.validate(requestWithToken(token1), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("First call failed: " + cause.message()));

            // Second call should use cached keys (no JWKS fetch)
            validator.validate(requestWithToken(token2), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("Second call failed: " + cause.message()))
                     .onSuccess(ctx -> assertThat(ctx.principal().value()).isEqualTo("user:user-2"));
        }
    }

    // ================== Test Helpers ==================

    /// #2156: the `Authorization` schemes JWT mode accepts come from `auth_schemes` (default `["Bearer"]`), and the
    /// scheme is matched case-insensitively (RFC 7235 section 2.1). A scheme outside the list is a missing credential,
    /// answered 401.
    @Nested
    class AuthSchemeTests {
        private static final String JWKS = "https://auth.example.com/.well-known/jwks.json";

        private JwtSecurityValidator validatorAccepting(List<String> schemes) {
            var config = JwtConfig.jwtConfig(JWKS, Option.empty(), Option.empty(), "role", 3600, 30, schemes).unwrap();

            return new JwtSecurityValidator(config, testKeyStore(rsaKeyPair.getPublic()));
        }

        private String validToken() {
            return buildToken(Map.of("sub", TEST_SUBJECT, "exp", futureExp(), "role", "ADMIN"));
        }

        @Test
        void validate_defaultSchemes_acceptsBearer() {
            validator.validate(requestWithAuthorization("Bearer " + validToken()), SecurityPolicy.bearerTokenRequired())
                     .onFailure(cause -> fail("the default must accept Bearer: " + cause.message()));
        }

        @Test
        void validate_defaultSchemes_refusesTokenScheme_401() {
            assertRefused401(validator, "Token " + validToken());
        }

        @Test
        void validate_configuredTokenScheme_isAccepted() {
            validatorAccepting(List.of("Bearer", "Token")).validate(requestWithAuthorization("Token " + validToken()),
                                                                    SecurityPolicy.bearerTokenRequired())
                                                          .onFailure(cause -> fail("a configured Token scheme must be accepted: "
                                                                                   + cause.message()))
                                                          .onSuccess(ctx -> assertThat(ctx.principal().value()).isEqualTo("user:" + TEST_SUBJECT));
        }

        @Test
        void validate_configuredTokenOnly_refusesBearer_401() {
            assertRefused401(validatorAccepting(List.of("Token")), "Bearer " + validToken());
        }

        @Test
        void validate_unknownScheme_isRefused_401() {
            assertRefused401(validatorAccepting(List.of("Bearer", "Token")), "Basic " + validToken());
        }

        @Test
        void validate_schemeMatch_isCaseInsensitive() {
            var tokenValidator = validatorAccepting(List.of("Bearer", "Token"));

            for (var scheme : List.of("token", "TOKEN", "ToKeN", "bearer", "BEARER")) {
                tokenValidator.validate(requestWithAuthorization(scheme + " " + validToken()),
                                        SecurityPolicy.bearerTokenRequired())
                              .onFailure(cause -> fail("scheme '" + scheme + "' must match case-insensitively: "
                                                       + cause.message()));
            }
        }

        /// tokenFor edges: no space, a non-space separator, a leading space or an empty header never yields a token.
        @Test
        void validate_schemeWithoutTokenSlice_isMissingCredential_401() {
            var target = validatorAccepting(List.of("Bearer"));

            for (var header : List.of("Bearer", "", " ", " Bearer " + validToken(), "Bearer\t" + validToken(),
                                      "BearerX " + validToken(), "Bearer" + validToken())) {
                assertRefused401(target, header);
            }
        }

        @Test
        void validate_schemeOnlyWithSpaces_isRefused_401() {
            var target = validatorAccepting(List.of("Bearer"));

            for (var header : List.of("Bearer ", "Bearer   ")) {
                target.validate(requestWithAuthorization(header), SecurityPolicy.bearerTokenRequired())
                      .onSuccess(ctx -> fail("'" + header + "' was accepted"))
                      .onFailure(cause -> assertThat(((SecurityError) cause).httpStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
            }
        }

        /// The token is the slice after the first space, trimmed: extra spaces around it do not corrupt it.
        @Test
        void validate_multipleSpacesBeforeToken_tokenIsTrimmed() {
            validatorAccepting(List.of("Bearer")).validate(requestWithAuthorization("Bearer    " + validToken() + "  "),
                                                           SecurityPolicy.bearerTokenRequired())
                                                 .onFailure(cause -> fail("padded token must be trimmed: " + cause.message()));
        }

        /// Whole-scheme equality: "Tok" never claims a "Token ..." header, and "Token" never claims "Tok ...".
        @Test
        void validate_prefixCollidingSchemes_matchWholeScheme() {
            var target = validatorAccepting(List.of("Tok", "Token"));

            for (var scheme : List.of("Tok", "Token")) {
                target.validate(requestWithAuthorization(scheme + " " + validToken()), SecurityPolicy.bearerTokenRequired())
                      .onFailure(cause -> fail(scheme + " must be accepted: " + cause.message()));
            }
            for (var scheme : List.of("To", "Tokens", "TokenX")) {
                assertRefused401(target, scheme + " " + validToken());
            }
            assertRefused401(validatorAccepting(List.of("Tok")), "Token " + validToken());
            assertRefused401(validatorAccepting(List.of("Token")), "Tok " + validToken());
        }

        private void assertRefused401(JwtSecurityValidator target, String authorization) {
            target.validate(requestWithAuthorization(authorization), SecurityPolicy.bearerTokenRequired())
                  .onSuccess(ctx -> fail("'" + authorization.substring(0, authorization.indexOf(' ')) + "' was accepted"))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class))
                  .onFailure(cause -> assertThat(((SecurityError) cause).httpStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        }
    }

    @Test
    void authenticate_mintsNone_onAnonymousPaths() {
        assertThat(validator.authenticate(requestWithoutToken(), SecurityPolicy.publicRoute()).map(Authenticated::mintedGrant).or(Option.none()).isPresent())
            .as("the Public path is anonymous: it mints no grant").isFalse();
        assertThat(validator.authenticate(requestWithoutToken(), SecurityPolicy.optional()).map(Authenticated::mintedGrant).or(Option.none()).isPresent())
            .as("the OptionalAuth path with no token is anonymous: it mints no grant").isFalse();
    }

    private static HttpRequestContext requestWithAuthorization(String value) {
        return HttpRequestContext.httpRequestContext("/test",
                                                     "GET",
                                                     Map.of(),
                                                     Map.of("Authorization", List.of(value)),
                                                     new byte[0],
                                                     "test-request-id");
    }

    private String buildToken(Map<String, Object> claims) {
        return buildRs256Token(claims, rsaKeyPair, TEST_KID);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static String buildRs256Token(Map<String, Object> claims, KeyPair keyPair, String kid) {
        var header = BASE64URL.encodeToString(
            ("{\"alg\":\"RS256\",\"kid\":\"" + kid + "\"}").getBytes(StandardCharsets.UTF_8));
        var payloadJson = toJson(claims);
        var payload = BASE64URL.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        var signedContent = header + "." + payload;

        try {
            var sig = Signature.getInstance("SHA256withRSA");
            sig.initSign(keyPair.getPrivate());
            sig.update(signedContent.getBytes(StandardCharsets.US_ASCII));
            var signature = BASE64URL.encodeToString(sig.sign());
            return signedContent + "." + signature;
        } catch (Exception e) {
            throw new AssertionError("Failed to sign test JWT", e);
        }
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static String toJson(Map<String, Object> map) {
        var sb = new StringBuilder("{");
        var first = true;
        for (var entry : map.entrySet()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append("\"").append(entry.getKey()).append("\":");
            if (entry.getValue() instanceof Number n) {
                sb.append(n);
            } else {
                sb.append("\"").append(entry.getValue()).append("\"");
            }
        }
        sb.append("}");
        return sb.toString();
    }

    private static long futureExp() {
        return System.currentTimeMillis() / 1000 + 3600;
    }

    private static long pastExp() {
        return System.currentTimeMillis() / 1000 - 3600;
    }

    private static HttpRequestContext requestWithToken(String token) {
        return HttpRequestContext.httpRequestContext("/test",
                                                     "GET",
                                                     Map.of(),
                                                     Map.of("Authorization", List.of("Bearer " + token)),
                                                     new byte[0],
                                                     "test-request-id");
    }

    private static HttpRequestContext requestWithoutToken() {
        return HttpRequestContext.httpRequestContext("/test",
                                                     "GET",
                                                     Map.of(),
                                                     Map.of(),
                                                     new byte[0],
                                                     "test-request-id");
    }

    /// Creates a test JwksKeyStore pre-loaded with the given public key under TEST_KID.
    private static JwksKeyStore testKeyStore(PublicKey publicKey) {
        var store = new JwksKeyStore("https://unused.example.com/.well-known/jwks.json", 3600);
        // Directly populate the cache via reflection-free approach: use the internal cache
        store.keyCache.put(TEST_KID, publicKey);
        store.lastFetchTime.set(System.currentTimeMillis());
        return store;
    }
}
