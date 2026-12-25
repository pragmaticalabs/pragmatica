// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

import org.pragmatica.aether.cli.cluster.ClusterBootstrapOrchestrator.BootstrapContext;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterIdentity;
import org.pragmatica.aether.config.cluster.CoreTopology;
import org.pragmatica.aether.config.cluster.InfrastructureConfig;
import org.pragmatica.aether.config.cluster.OperationsConfig;
import org.pragmatica.aether.environment.NodeAddress;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.utils.Causes.cause;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// Bootstrap stores the admin key with a lost first answer (#4582). The server answers a resend of the same create
/// with success (`ApiKeyWriteConflictTest`); here the CLI sends the same body again and then writes its key file.
class BootstrapPhaseFormationKeyResendTest {
    private static final String API_KEY = "bootstrap-api-key";

    private final List<String> keyBodies = new ArrayList<>();
    private HttpOperations originalHttp;
    private String originalHome;

    @TempDir
    Path home;

    @BeforeEach
    void setUp() {
        originalHttp = ClusterHttpClient.HTTP_OPS_REF.get();
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        ClusterHttpClient.HTTP_OPS_REF.set(new LosingFirstKeyAnswer());
    }

    @AfterEach
    void tearDown() {
        ClusterHttpClient.HTTP_OPS_REF.set(originalHttp);
        System.setProperty("user.home", originalHome);
    }

    @Test
    void finalizeClusterFormation_resendsTheSameKeyAndWritesTheKeyFile_whenTheFirstAnswerIsLost() {
        BootstrapPhaseFormation.finalizeClusterFormation(context(), API_KEY).onFailure(cause -> fail("formation failed: " + cause.message()));
        assertThat(keyBodies).hasSize(2);
        assertThat(keyBodies.getLast()).isEqualTo(keyBodies.getFirst());
        assertThat(home.resolve(".aether/clusters/prod/api-key")).hasContent(API_KEY);
    }

    private static BootstrapContext context() {
        var config = ClusterBootstrapConfig.clusterBootstrapConfig(ClusterIdentity.clusterIdentity("prod", "1.0.0").unwrap(),
                                                                   CoreTopology.defaultCoreTopology(),
                                                                   Map.of(),
                                                                   Map.of(),
                                                                   InfrastructureConfig.infrastructureConfig(),
                                                                   OperationsConfig.defaultOperationsConfig(),
                                                                   Map.of());

        return BootstrapContext.bootstrapContext(config,
                                                 BootstrapState.initialState(config.cluster().name(),
                                                                             "h",
                                                                             "now"),
                                                 List.of(),
                                                 List.of(NodeAddress.nodeAddress("node-1", "127.0.0.1", Option.empty())));
    }

    private final class LosingFirstKeyAnswer implements HttpOperations {
        @SuppressWarnings("unchecked")
        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            if (request.uri().getPath().endsWith("/api/v1/cluster/keys")) {
                keyBodies.add(bodyOf(request));
                if (keyBodies.size() == 1) {
                    return Causes.cause("answer lost").promise();
                }
            }

            return Promise.success((HttpResult<T>) new HttpResult<>(200,
                                                                    HttpHeaders.of(Map.of(), (_, _) -> true),
                                                                    "{}"));
        }
    }

    private static String bodyOf(HttpRequest request) {
        var body = new StringBuilder();

        request.bodyPublisher().ifPresent(publisher -> publisher.subscribe(new BodyCollector(body)));

        return body.toString();
    }

    private record BodyCollector(StringBuilder body) implements Flow.Subscriber<ByteBuffer> {
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ByteBuffer chunk) {
            body.append(StandardCharsets.UTF_8.decode(chunk));
        }

        @Override
        public void onError(Throwable error) {
            fail("request body could not be read", error);
        }

        @Override
        public void onComplete() {}
    }
}
