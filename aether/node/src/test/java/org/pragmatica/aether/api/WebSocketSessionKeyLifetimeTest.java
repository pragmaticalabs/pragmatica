// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.security.StoredApiKeys;
import org.pragmatica.http.websocket.WebSocketSession;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;

/// A WebSocket session ends with the key it was opened with: the record of that key decides, re-read when an API-key
/// record changes and on every tick. Pinned here on the owner of the sessions, over a real KV store.
@Timeout(60)
class WebSocketSessionKeyLifetimeTest {
    private static final String KEY_ID = "ws-key";
    private static final String KEY = "ws-key-value-0001";
    private static final String OTHER_KEY = "ws-key-value-0002";
    private static final String CONFIG_KEY = "config-key-value-1";
    private static final long AUTH_TIMEOUT_MS = 30_000;
    private static final long WAIT_SECONDS = 10;
    private static final TimeSpan NEVER = TimeSpan.timeSpan(1).hours();
    private static final TimeSpan TICK = TimeSpan.timeSpan(50).millis();

    private final StoredApiKeys keys = StoredApiKeys.storedApiKeys();
    private WebSocketAuthenticator authenticator = authenticator(NEVER);

    @AfterEach
    void stopTick() {
        authenticator.stop();
    }

    @Test
    void recheck_keepsTheSession_whileItsKeyIsActive() {
        keys.putActive(KEY_ID, KEY);
        var session = authenticated("s1", KEY);

        authenticator.recheckSessions();

        assertOpen(session);
    }

    @Test
    void recheck_endsTheSession_whenItsKeyIsRevoked() {
        keys.putActive(KEY_ID, KEY);
        var session = authenticated("s1", KEY);

        keys.putRevoked(KEY_ID, KEY, 0);
        authenticator.recheckSessions();

        assertEnded(session);
    }

    @Test
    void recheck_endsTheSession_whenTheRecordOfItsKeyIsRemoved() {
        keys.putActive(KEY_ID, KEY);
        var session = authenticated("s1", KEY);

        keys.remove(KEY_ID);
        authenticator.recheckSessions();

        assertEnded(session);
    }

    @Test
    void recheck_endsTheSession_whenItsKeyIdNowHoldsAnotherKey() {
        keys.putActive(KEY_ID, KEY);
        var session = authenticated("s1", KEY);

        keys.putActive(KEY_ID, OTHER_KEY);
        authenticator.recheckSessions();

        assertEnded(session);
    }

    @Test
    void recheck_endsOnlyTheSessionsOfTheEndedKey() {
        keys.putActive(KEY_ID, KEY);
        keys.putActive("other-key", OTHER_KEY);
        var ended = authenticated("s1", KEY);
        var kept = authenticated("s2", OTHER_KEY);

        keys.putRevoked(KEY_ID, KEY, 0);
        authenticator.recheckSessions();

        assertEnded(ended);
        assertOpen(kept);
    }

    /// A config-file key has no record. A stored record that happens to carry the same name does not decide for it.
    @Test
    void recheck_keepsTheSession_ofAConfigFileKey() {
        keys.putRevoked("config-key", KEY, 0);
        var session = authenticated("s1", CONFIG_KEY);

        authenticator.recheckSessions();

        assertOpen(session);
    }

    /// The end of a grace period writes no record, so only the tick can see it.
    @Test
    void tick_endsTheSession_whenTheGracePeriodRunsOut() throws InterruptedException {
        authenticator = authenticator(TICK);
        keys.putRevoked(KEY_ID, KEY, 2_000);
        var session = authenticated("s1", KEY);

        authenticator.recheckSessions();
        assertOpen(session);
        authenticator.start();

        assertThat(session.closed.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("closed by the tick").isTrue();
        assertEnded(session);
    }

    @Test
    void stop_endsTheTick() throws InterruptedException {
        authenticator = authenticator(TICK);
        keys.putActive(KEY_ID, KEY);
        keys.putActive("other-key", OTHER_KEY);
        var first = authenticated("s1", KEY);
        var second = authenticated("s2", OTHER_KEY);

        authenticator.start();
        keys.remove(KEY_ID);
        assertThat(first.closed.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("control: the tick runs").isTrue();
        authenticator.stop();
        // One tick may already be running when stop() is called; the record goes only after it is over.
        Thread.sleep(200);
        keys.remove("other-key");

        assertThat(second.closed.await(500, TimeUnit.MILLISECONDS)).as("no tick after stop").isFalse();
    }

    private WebSocketAuthenticator authenticator(TimeSpan recheckInterval) {
        var configured = Map.of(CONFIG_KEY, new ApiKeyEntry("config-key", Set.of("service"), "VIEWER"));

        return WebSocketAuthenticator.webSocketAuthenticator(keys.validator(configured),
                                                             true,
                                                             AUTH_TIMEOUT_MS,
                                                             recheckInterval);
    }

    private RecordingSession authenticated(String id, String key) {
        var session = new RecordingSession(id);

        authenticator.onOpen(session);
        authenticator.onMessage(session, "{\"type\":\"AUTH\",\"apiKey\":\"" + key + "\"}");
        assertThat(authenticator.isAuthenticated(id)).as("control: the key opens a session").isTrue();

        return session;
    }

    private void assertOpen(RecordingSession session) {
        assertThat(session.isOpen()).isTrue();
        assertThat(authenticator.isAuthenticated(session.id())).isTrue();
    }

    private void assertEnded(RecordingSession session) {
        assertThat(authenticator.isAuthenticated(session.id())).as("receives nothing more").isFalse();
        assertThat(session.isOpen()).as("closed").isFalse();
        assertThat(session.sent.getLast()).isEqualTo("{\"type\":\"AUTH_FAILED\",\"reason\":\"key_ended\"}");
        assertThat(authenticator.onMessage(session, "{}")).as("a later message is refused, not passed on").isTrue();
    }

    private static final class RecordingSession implements WebSocketSession {
        private final String id;
        private final List<String> sent = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        RecordingSession(String id) {
            this.id = id;
        }

        @Override public String id() {return id;}
        @Override public void send(String text) {sent.add(text);}
        @Override public void send(byte[] binary) {}
        @Override public void close() {closed.countDown();}
        @Override public boolean isOpen() {return closed.getCount() > 0;}
    }
}
