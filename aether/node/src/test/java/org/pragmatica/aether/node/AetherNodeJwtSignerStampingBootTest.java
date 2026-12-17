// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.ApiVersioningDetection;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.AuthSchemes;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.JwtKeyMode;
import org.pragmatica.aether.config.JwtSecret;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.HttpAuthenticator;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.resource.token.JwtClaims;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.TlsConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3800 E3/E4, Aether runtime (RULING C-3800-1): a REAL node boot (as AetherNodeContentStorageWiringBootTest), then the
/// application's JwtSigner provisioned through the process-wide SpiResourceProvider the node installed, in the context
/// the per-slice wrapper builds (the slice composite ConfigurationProvider attached, nothing else supplied).
///
/// E4: the node stamps the signing extension from the SAME JwtConfig its AppHttpServer authenticator is built from
/// (SecurityValidator.jwtValidator(config.appHttp().jwtConfig())); the paired test changes nothing but the app-http
/// security (api-key, no JwtConfig): the stamp is absent and provision refuses.
/// E3: a token the provisioned signer issues verifies with HttpAuthenticator.jwtValidator over that config; one signed
/// with any other secret is refused.
class AetherNodeJwtSignerStampingBootTest {
    private static final String SECRET = "a-test-only-shared-secret-of-32-bytes!";
    private static final String OTHER_SECRET = "a-different-shared-secret-of-32-bytes!";
    private static final String JWT_SECTION = "jwt";

    private AetherNode node;

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    private static JwtConfig hs256(String secret) {
        return JwtConfig.jwtConfig("", Option.empty(), Option.empty(), "role", 3600, 30, AuthSchemes.DEFAULT,
                                   JwtKeyMode.HS256, Option.some(JwtSecret.jwtSecret(secret).unwrap()))
                        .unwrap();
    }

    private AetherNode boot(AppHttpConfig appHttp, ConfigurationProvider configProvider) {
        var self = NodeId.nodeId("jwt-signer-stamping-boot-test").unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());
        var config = AetherNodeConfig.builder()
                                                                  .self(self)
                                                                  .coreNodes(List.of(selfInfo))
                                                                  .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                                                  .sliceConfig(SliceConfig.sliceConfig())
                                                                  .artifactRepo(DHTConfig.FULL)
                                                                  .coreMax(1)
                                                                  .appHttp(appHttp)
                                                                  .tls(Option.none())
                                                                  .quicTls(TlsConfig.selfSignedMutual())
                                                                  .certificateProvider(Option.none())
                                                                  .configProvider(Option.some(configProvider))
                                                                  .environment(Option.none())
                                                                  .managementHttpProtocol(HttpProtocol.H1)
                                                                  .storageConfig(HermeticStorage.nodeStorageIn(tempDir, false))
                                                                  .build()
                                                                  .withStorageEncryption(Option.none());

        return AetherNode.aetherNode(config, () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
    }

    private static AppHttpConfig jwtAppHttp(JwtConfig jwt) {
        return AppHttpConfig.appHttpConfig(true, ClusterTestPorts.freeClusterPort(), Map.of(), AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                           SecurityMode.JWT, Option.some(jwt), HttpProtocol.H1, ApiVersioningDetection.PATH,
                                           AppHttpConfig.DEFAULT_API_VERSION_HEADER)
                            .unwrap();
    }

    private static AppHttpConfig apiKeyAppHttp() {
        return AppHttpConfig.appHttpConfig(true, ClusterTestPorts.freeClusterPort(), Map.of(), AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                           SecurityMode.API_KEY, Option.empty(), HttpProtocol.H1, ApiVersioningDetection.PATH,
                                           AppHttpConfig.DEFAULT_API_VERSION_HEADER)
                            .unwrap();
    }

    /// The signer as a slice's `ctx.resources().provide(JwtSigner.class, "jwt")` gets it on a node.
    private static Result<JwtSigner> provisionSigner(ConfigurationProvider composite) {
        var spi = ResourceProvider.instance()
                                  .fold(() -> fail("the node installs the SPI provider as the process-wide ResourceProvider"),
                                        provider -> provider);
        var context = ProvisioningContext.provisioningContext().withExtension(ConfigurationProvider.class, composite);

        return spi.provide(JwtSigner.class, JWT_SECTION, context).await();
    }

    private static String token(JwtSigner signer) {
        return signer.sign(JwtClaims.jwtClaims("user-7", Duration.ofMinutes(5), Map.of("role", "ADMIN")).unwrap()).unwrap();
    }

    private static boolean runtimeAccepts(JwtConfig runtimeConfig, String token) {
        var request = HttpRequestContext.httpRequestContext("/t", "GET", Map.of(),
                                                            Map.of("Authorization", List.of("Bearer " + token)),
                                                            new byte[0], "req");

        return HttpAuthenticator.jwtValidator(runtimeConfig).validate(request, SecurityPolicy.bearerTokenRequired()).isSuccess();
    }

    @Test
    @Timeout(value = 90, unit = SECONDS)
    void jwtNode_stampsTheSigningExtension_andTheProvisionedSignersTokenVerifiesWithTheRuntimeAuthenticator() {
        var runtimeConfig = hs256(SECRET);
        var composite = ConfigurationProvider.builder().build();

        node = boot(jwtAppHttp(runtimeConfig), composite);

        var signer = provisionSigner(composite).fold(cause -> fail("E4: the node must stamp the signing extension from its JwtConfig; provision failed: "
                                                                  + cause.message()),
                                                     provisioned -> provisioned);

        assertThat(runtimeAccepts(runtimeConfig, token(signer))).as("E3: own token verifies with the runtime authenticator").isTrue();
        assertThat(runtimeAccepts(hs256(OTHER_SECRET), token(signer))).as("E3: a verifier over any other secret refuses it").isFalse();
    }

    @Test
    @Timeout(value = 90, unit = SECONDS)
    void apiKeyNode_stampsNothing_provisionRefusesNamingTheSigningRefusal() {
        var composite = ConfigurationProvider.builder().build();

        node = boot(apiKeyAppHttp(), composite);

        provisionSigner(composite).onSuccess(_ -> fail("E2/E4: no JWT authenticator, no stamp: provision must refuse"))
                                  .onFailure(cause -> assertThat(cause.message()).as("the refusal names signing").contains("sign"));
    }
}
