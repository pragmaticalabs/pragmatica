// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The declared-route view's matching and its feed (#3389): which committed rows a request reaches. The end-to-end answers (503 and 404
/// through a real listener, fed by the leader's real writes) are in the node module's `DeclaredRouteLookupTest`; this pins the matcher.
class DeclaredRouteViewTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final RouteState.Declared DECLARED = RouteState.Declared.declared();
    private static final RouteState.Failed FAILED = RouteState.Failed.failed("boom");

    private final DeclaredRouteView view = DeclaredRouteView.declaredRouteView();

    private void put(String method, String template, RouteState state) {
        var key = new DeclaredRouteKey(ARTIFACT, method, template);
        var value = DeclaredRouteValue.declaredRouteValue("blueprint", "attempt", state);

        view.onPut(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));
    }

    private void remove(String method, String template) {
        view.onRemove(new ValueRemove<>(new KVCommand.Remove<>(new DeclaredRouteKey(ARTIFACT, method, template)), Option.none()));
    }

    @Test
    void emptyView_answersNoState() {
        assertThat(view.statesOf("GET", "/orders/17")).isEmpty();
    }

    @Test
    void parameterRoute_matchesItsArityAndNoOther() {
        put("GET", "/orders/{id}", DECLARED);

        assertThat(view.statesOf("GET", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17/")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders")).isEmpty();
        assertThat(view.statesOf("GET", "/orders/17/lines")).isEmpty();
    }

    @Test
    void literalRoute_matchesItsOwnPathAndEveryPathBelowIt() {
        put("GET", "/orders", DECLARED);

        assertThat(view.statesOf("GET", "/orders")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17/lines")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/ordersx")).isEmpty();
    }

    @Test
    void prefix_isComparedAtASegmentBoundary() {
        put("GET", "/orders/{id}", DECLARED);

        assertThat(view.statesOf("GET", "/ordersx/17")).isEmpty();
        assertThat(view.statesOf("GET", "/customers/17")).isEmpty();
    }

    @Test
    void method_isMatchedWithoutRegardToCase() {
        put("get", "/orders/{id}", DECLARED);

        assertThat(view.statesOf("GET", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("Get", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("POST", "/orders/17")).isEmpty();
    }

    /// Red when: the row's method is not the key's (`ofTemplate` fed a fixed "GET"): a non-GET row would answer a GET and never its own method.
    @Test
    void method_aNonGetRowMatchesItsOwnMethodAndNoOther() {
        put("POST", "/orders/{id}", DECLARED);

        assertThat(view.statesOf("POST", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17")).isEmpty();
        assertThat(view.statesOf("DELETE", "/orders/17")).isEmpty();
    }

    @Test
    void spacerRoute_matchesOnlyAPathThatNamesItsLiteral() {
        put("GET", "/orders/{id}/lines", DECLARED);

        assertThat(view.statesOf("GET", "/orders/17/lines")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17/notes")).isEmpty();
    }

    /// The hosting router matches a spacer by the slot it was declared at; so does the view (Row carries `spacerSlots`). `/users/edit/42`
    /// names the literal at the wrong slot, so it does not reach `/users/{id}/edit`.
    @Test
    void spacerRoute_isMatchedByPositionNotMembership() {
        put("GET", "/users/{id}/edit", DECLARED);

        assertThat(view.statesOf("GET", "/users/42/edit")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/users/edit/42")).isEmpty();
    }

    @Test
    void everyReachedRowIsReported_nonMatchingRowsAreNot() {
        put("GET", "/orders/{id}", DECLARED);
        put("GET", "/orders/{id}/lines", FAILED);
        put("GET", "/customers/{id}", DECLARED);

        assertThat(view.statesOf("GET", "/orders/17")).containsExactly(DECLARED);
        assertThat(view.statesOf("GET", "/orders/17/lines")).containsExactly(FAILED);
    }

    @Test
    void put_replacesTheStateOfARow() {
        put("GET", "/orders/{id}", DECLARED);
        put("GET", "/orders/{id}", FAILED);

        assertThat(view.statesOf("GET", "/orders/17")).containsExactly(FAILED);
    }

    @Test
    void remove_dropsTheRow() {
        put("GET", "/orders/{id}", DECLARED);
        remove("GET", "/orders/{id}");

        assertThat(view.statesOf("GET", "/orders/17")).isEqualTo(List.of());
    }
}
