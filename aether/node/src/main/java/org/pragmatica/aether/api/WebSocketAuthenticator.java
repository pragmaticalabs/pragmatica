// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.http.security.SessionCredential;
import org.pragmatica.http.websocket.WebSocketSession;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Authenticates the WebSocket sessions of the management server and owns them for as long as they are open.
///
/// **A session ends with its key.** Every authenticated session is re-checked against the record of the key it was opened
/// with when an API-key record changes ([#recheckSessions]) and on a periodic tick ([#start]); once the key has ended, or
/// its record is gone, the session is dropped from the authenticated set and closed. The tick covers what no record
/// change announces: a grace period running out. A session opened with a config-file key has no record and stays.
@SuppressWarnings({"JBCT-RET-01", "JBCT-RET-03"})
public final class WebSocketAuthenticator {
    private static final Logger log = LoggerFactory.getLogger(WebSocketAuthenticator.class);
    private static final long DEFAULT_AUTH_TIMEOUT_MS = 5_000;
    /// How often every authenticated session is re-checked. A chosen default, not derived from anything.
    private static final TimeSpan DEFAULT_RECHECK_INTERVAL = TimeSpan.timeSpan(30).seconds();
    private static final JsonMapper JSON = JsonMapper.defaultJsonMapper();
    private static final String AUTH_TYPE = "AUTH";

    private final SecurityValidator securityValidator;
    private final boolean securityEnabled;
    private final long authTimeoutMs;
    private final TimeSpan recheckInterval;
    private final Map<String, AuthenticatedSession> authenticatedSessions = new ConcurrentHashMap<>();
    private final Map<String, Long> pendingSessions = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    private final AtomicReference<Option<ScheduledFuture<?>>> recheckTask = new AtomicReference<>(Option.none());

    private WebSocketAuthenticator(SecurityValidator securityValidator,
                                   boolean securityEnabled,
                                   long authTimeoutMs,
                                   TimeSpan recheckInterval) {
        this.securityValidator = securityValidator;
        this.securityEnabled = securityEnabled;
        this.authTimeoutMs = authTimeoutMs;
        this.recheckInterval = recheckInterval;
    }

    public static WebSocketAuthenticator webSocketAuthenticator(SecurityValidator securityValidator,
                                                                boolean securityEnabled) {
        return webSocketAuthenticator(securityValidator, securityEnabled, DEFAULT_AUTH_TIMEOUT_MS);
    }

    public static WebSocketAuthenticator webSocketAuthenticator(SecurityValidator securityValidator,
                                                                boolean securityEnabled,
                                                                long authTimeoutMs) {
        return webSocketAuthenticator(securityValidator, securityEnabled, authTimeoutMs, DEFAULT_RECHECK_INTERVAL);
    }

    /// Test seam: an explicit re-check interval.
    static WebSocketAuthenticator webSocketAuthenticator(SecurityValidator securityValidator,
                                                         boolean securityEnabled,
                                                         long authTimeoutMs,
                                                         TimeSpan recheckInterval) {
        return new WebSocketAuthenticator(securityValidator, securityEnabled, authTimeoutMs, recheckInterval);
    }

    /// Starts the periodic re-check. A second call changes nothing, and neither does a call after [#stop].
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }

        recheckTask.set(Option.some(SharedScheduler.scheduleAtFixedRate(this::recheckSessions, recheckInterval)));
        // Read after the task is stored: a stop() that came before, or in between, found no task to cancel.
        if (stopped.get()) {
            cancelRecheck();
        }
    }

    /// Stops the periodic re-check for good: a later [#start], or one running at the same time, leaves no tick behind.
    public void stop() {
        stopped.set(true);
        cancelRecheck();
    }

    private void cancelRecheck() {
        recheckTask.getAndSet(Option.none()).onPresent(task -> task.cancel(false));
    }

    /// Ends every authenticated session whose key has ended.
    public void recheckSessions() {
        authenticatedSessions.values()
                             .stream()
                             .filter(authenticated -> !authenticated.credential()
                                                                    .stillHolds())
                             .forEach(this::endSession);
    }

    /// Leaving the authenticated set comes first: from then on nothing is broadcast to the session, and what it sends is
    /// refused. A tick and a record change may find the same session; only the one that removes it closes it.
    private void endSession(AuthenticatedSession authenticated) {
        var session = authenticated.session();

        if (!authenticatedSessions.remove(session.id(), authenticated)) {
            return;
        }

        AuditLog.wsAuthFailure(session.id(), "key_ended");
        session.send("{\"type\":\"AUTH_FAILED\",\"reason\":\"key_ended\"}");
        session.close();
    }

    public boolean onOpen(WebSocketSession session) {
        if (!securityEnabled) {
            return true;
        }

        pendingSessions.put(session.id(), System.currentTimeMillis());
        session.send("{\"type\":\"AUTH_REQUIRED\"}");
        startAuthTimeout(session);

        return false;
    }

    public boolean onMessage(WebSocketSession session, String text) {
        return onMessage(session,
                         text,
                         () -> {});
    }

    /// Variant that runs `onAuthSuccess` immediately after a session authenticates, so a feed can
    /// deliver its initial state on the authenticated path (#293; the removed dashboard feed was its
    /// only production caller, the status and event feeds send none). The callback fires only
    /// on a fresh successful authentication, never on already-authenticated or failed messages.
    public boolean onMessage(WebSocketSession session, String text, Runnable onAuthSuccess) {
        if (!securityEnabled || authenticatedSessions.containsKey(session.id())) {
            return false;
        }

        if (pendingSessions.containsKey(session.id())) {
            return handleAuthMessage(session, text, onAuthSuccess);
        }

        session.send("{\"type\":\"AUTH_FAILED\",\"reason\":\"not_authenticated\"}");
        session.close();

        return true;
    }

    public boolean isAuthenticated(String sessionId) {
        return ! securityEnabled || authenticatedSessions.containsKey(sessionId);
    }

    public void onClose(WebSocketSession session) {
        authenticatedSessions.remove(session.id());
        pendingSessions.remove(session.id());
    }

    private void startAuthTimeout(WebSocketSession session) {
        Thread.startVirtualThread(() -> waitAndExpireSession(session));
    }

    @SuppressWarnings("JBCT-PAT-01")
    private void waitAndExpireSession(WebSocketSession session) {
        try {
            Thread.sleep(authTimeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            return;
        }

        if (pendingSessions.remove(session.id()) != null) {
            log.warn("WebSocket auth timeout for session {}", session.id());
            AuditLog.wsAuthFailure(session.id(), "timeout");
            session.send("{\"type\":\"AUTH_TIMEOUT\",\"message\":\"Authentication timeout - connection closed\"}");
            session.close();
        }
    }

    @SuppressWarnings("JBCT-PAT-01")
    private boolean handleAuthMessage(WebSocketSession session, String text, Runnable onAuthSuccess) {
        var parsed = JSON.readString(text, AuthMessage.class);

        if (parsed.isFailure() || !AUTH_TYPE.equals(parsed.unwrap().type())) {
            session.send("{\"type\":\"AUTH_FAILED\",\"reason\":\"invalid_message\"}");

            return true;
        }

        return parsed.unwrap()
                     .apiKey()
                     .filter(key -> !key.isEmpty())
                     .fold(() -> refuseMissingKey(session),
                           key -> validateApiKeyAndRespond(session, key, onAuthSuccess));
    }

    private boolean refuseMissingKey(WebSocketSession session) {
        AuditLog.wsAuthFailure(session.id(), "empty_key");
        session.send("{\"type\":\"AUTH_FAILED\",\"reason\":\"missing_key\"}");
        session.close();

        return true;
    }

    @SuppressWarnings("JBCT-PAT-01")
    private boolean validateApiKeyAndRespond(WebSocketSession session, String apiKey, Runnable onAuthSuccess) {
        var headers = Map.of("x-api-key", List.of(apiKey));
        var context = HttpRequestContext.httpRequestContext("/ws", "GET", Map.of(), headers, "ws-auth");
        var result = securityValidator.sessionCredential(context);

        if (result.isSuccess()) {
            acceptSession(session, result.unwrap(), onAuthSuccess);
        } else {
            rejectSession(session);
        }

        return true;
    }

    /// The key is checked again once the session is registered: a re-check that ran since the key was validated could not
    /// see the session. Whichever comes second, the registration or the end of the key, finds the other.
    private void acceptSession(WebSocketSession session, SessionCredential credential, Runnable onAuthSuccess) {
        var authenticated = AuthenticatedSession.authenticatedSession(session, credential);

        pendingSessions.remove(session.id());
        authenticatedSessions.put(session.id(), authenticated);
        if (!credential.stillHolds()) {
            endSession(authenticated);

            return;
        }

        AuditLog.wsAuthSuccess(session.id(),
                               credential.context().principal().value());
        session.send("{\"type\":\"AUTH_SUCCESS\"}");
        onAuthSuccess.run();
    }

    private void rejectSession(WebSocketSession session) {
        pendingSessions.remove(session.id());
        AuditLog.wsAuthFailure(session.id(), "invalid_key");
        session.send("{\"type\":\"AUTH_FAILED\",\"reason\":\"invalid_key\"}");
        session.close();
    }

    private record AuthenticatedSession(WebSocketSession session, SessionCredential credential) {
        static AuthenticatedSession authenticatedSession(WebSocketSession session, SessionCredential credential) {
            return new AuthenticatedSession(session, credential);
        }
    }

    record AuthMessage(String type, Option<String> apiKey) {}
}
