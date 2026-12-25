// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.config.AlertConfig.WebhookConfig;
import org.pragmatica.aether.config.AlertConfig.EventConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.OwnerLifetime;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// JSON assembled by hand outside the events and status endpoints still has to parse whatever the strings in it hold.
class HandBuiltJsonEncodingTest {
    /// A quote, a backslash and a control character with no short escape.
    private static final String HOSTILE = "a\"b\\c\u0001d";
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    @Test
    void alertWebhookBody_parses_whenThresholdMetricAndNodeIdAreHostile() {
        var body = webhookBody(new AlertEvent.ThresholdAlert(HOSTILE,
                                                             1L,
                                                             AlertEvent.Severity.WARNING,
                                                             HOSTILE,
                                                             NodeId.nodeId(HOSTILE).unwrap(),
                                                             2.0,
                                                             1.0));

        assertThat(parsed(body).toString()).contains("metric=" + HOSTILE, "nodeId=" + HOSTILE, "alertId=" + HOSTILE);
    }

    private static Object parsed(String json) {
        return MAPPER.readString(json, new TypeToken<java.util.Map<String, Object>>() {}).unwrap();
    }

    private static String webhookBody(AlertEvent event) {
        var requests = new CopyOnWriteArrayList<HttpRequest>();
        var webhook = WebhookConfig.webhookConfig(true, List.of("http://127.0.0.1:1/hook"), 0, timeSpan(5).seconds())
                                   .unwrap();
        var config = AlertConfig.alertConfig(true, webhook, EventConfig.eventConfig(true).unwrap(), 0.05).unwrap();
        var forwarder = AlertForwarder.alertForwarder(config,
                                                      OwnerLifetime.ownerLifetime(),
                                                      Option.some(recording(requests)));

        forwarder.forward(event).await(timeSpan(5).seconds());
        forwarder.close();

        return bodyOf(requests.getFirst());
    }

    private static HttpOperations recording(List<HttpRequest> requests) {
        return new HttpOperations() {
            @Override
            public <T> Promise<HttpResult<T>> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Promise<HttpResult<String>> sendString(HttpRequest request) {
                requests.add(request);

                return Promise.success(new HttpResult<>(200,
                                                        java.net.http.HttpHeaders.of(java.util.Map.of(), (_, _) -> true),
                                                        ""));
            }
        };
    }

    private static String bodyOf(HttpRequest request) {
        var collector = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);

        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                collector.onSubscribe(subscription);
            }

            @Override
            public void onNext(ByteBuffer item) {
                collector.onNext(List.of(item));
            }

            @Override
            public void onError(Throwable failure) {
                collector.onError(failure);
            }

            @Override
            public void onComplete() {
                collector.onComplete();
            }
        });

        return collector.getBody().toCompletableFuture().join();
    }
}
