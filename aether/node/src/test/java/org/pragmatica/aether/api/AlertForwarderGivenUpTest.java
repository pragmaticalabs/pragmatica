// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.api.AlertForwarder.AlertForwarderError.AllWebhooksFailed;
import org.pragmatica.aether.api.AlertForwarder.AlertForwarderError.Stopped;
import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.config.AlertConfig.EventConfig;
import org.pragmatica.aether.config.AlertConfig.WebhookConfig;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3678: what `forward` reports once the webhooks were given up. No retries are configured, so the first failed send is the last;
/// a scripted client answers, and there is no socket, thread or clock.
class AlertForwarderGivenUpTest {
    private static final String SECRET = "s3cr3t-token";
    private static final String CHAT = "https://chat.example.com/services/" + SECRET;
    private static final String PAGER = "https://pager.example.com/hook?key=" + SECRET;
    private static final String NOT_DELIVERED = "was not delivered";

    private final ScriptedHttp http = new ScriptedHttp();
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture(AlertForwarder.class, Level.DEBUG, false);
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void everyWebhookGivenUp_failsTheForward_namingEachHostOnly() {
        http.answers.add(reply(500));
        http.answers.add(Causes.cause("connection refused").promise());
        var cause = failureOf(forward(forwarder(CHAT, PAGER)));

        assertThat(cause).isInstanceOf(AllWebhooksFailed.class);
        assertThat(cause.message()).contains("chat.example.com", "pager.example.com").doesNotContain(SECRET);
        assertNoSecretLogged();
    }

    @Test
    void someWebhooksGivenUp_succeedsWithOneWarnNamingTheHostThatMissedIt() {
        http.answers.add(reply(200));
        http.answers.add(reply(500));
        var forwarded = forward(forwarder(CHAT, PAGER));

        assertThat(forwarded.await(timeSpan(1).seconds()).isSuccess()).isTrue();
        assertThat(capture.messages(Level.WARN)).filteredOn(line -> line.contains(NOT_DELIVERED))
                                                .singleElement()
                                                .asString()
                                                .contains("1 of 2", "pager.example.com")
                                                .doesNotContain("chat.example.com");
        assertNoSecretLogged();
    }

    @Test
    void everyWebhookReached_succeedsWithoutAWarn() {
        http.answers.add(reply(200));
        http.answers.add(reply(204));
        var forwarder = forwarder(CHAT, PAGER);

        assertThat(forward(forwarder).await(timeSpan(1).seconds()).isSuccess()).isTrue();
        assertThat(capture.messages(Level.WARN)).isEmpty();
        assertThat(forwarder.givenUpCount()).isZero();
    }

    /// One webhook given up and the other stopped is a stop: the close decides, not the count.
    @Test
    void aStopBesideAGivenUpWebhook_staysAStop() {
        var inFlight = Promise.<HttpResult<String>> promise();

        http.answers.add(reply(500));
        http.answers.add(inFlight);
        var forwarder = forwarder(CHAT, PAGER);
        var forwarded = forward(forwarder);

        forwarder.close();
        inFlight.resolve(Causes.cause("connection reset").result());
        var cause = failureOf(forwarded);

        assertThat(cause).isInstanceOf(Stopped.class);
        assertThat(cause.message()).contains("pager.example.com").doesNotContain(SECRET);
    }

    @Test
    void givenUpCount_countsEverySendGivenUp() {
        http.answers.addAll(List.of(reply(500), reply(500), reply(200), reply(500)));
        var forwarder = forwarder(CHAT, PAGER);

        forward(forwarder);
        forward(forwarder);

        assertThat(forwarder.givenUpCount()).isEqualTo(3L);
    }

    @Test
    void urlThatDoesNotParse_isGivenUpWithoutPrintingIt() {
        var cause = failureOf(forward(forwarder("https://chat example.com/" + SECRET)));

        assertThat(cause).isInstanceOf(AllWebhooksFailed.class);
        assertThat(cause.message()).doesNotContain(SECRET);
        assertNoSecretLogged();
    }

    private void assertNoSecretLogged() {
        assertThat(capture.messages()).isNotEmpty().noneMatch(line -> line.contains(SECRET));
    }

    private static Promise<Unit> forward(AlertForwarder forwarder) {
        return forwarder.forward(AlertEvent.AlertResolved.resolved("a-1", "test"));
    }

    private static Cause failureOf(Promise<Unit> forwarded) {
        return forwarded.await(timeSpan(1).seconds())
                        .fold(cause -> cause, _ -> Causes.cause("the forward succeeded"));
    }

    private static Promise<HttpResult<String>> reply(int status) {
        return Promise.success(new HttpResult<>(status, HttpHeaders.of(Map.of(), (_, _) -> true), ""));
    }

    private AlertForwarder forwarder(String... urls) {
        var webhook = WebhookConfig.webhookConfig(true, List.of(urls), 0, timeSpan(5).seconds()).unwrap();
        var config = AlertConfig.alertConfig(true, webhook, EventConfig.eventConfig(true).unwrap(), 0.05).unwrap();

        return AlertForwarder.alertForwarder(config, OwnerLifetime.ownerLifetime(new FakeOwnerSeam()), Option.some(http));
    }

    /// Answers each send with the next scripted promise.
    private static final class ScriptedHttp implements HttpOperations {
        private final List<Promise<HttpResult<String>>> answers = new ArrayList<>();

        @Override
        public Promise<HttpResult<String>> sendString(HttpRequest request) {
            return answers.removeFirst();
        }

        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            throw new AssertionError("the forwarder sends strings");
        }
    }
}
