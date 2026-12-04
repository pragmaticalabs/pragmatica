// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DepartureViewRuns.completed;
import static org.pragmatica.dht.DepartureViewRuns.entry;
import static org.pragmatica.dht.DepartureViewRuns.holding;
import static org.pragmatica.dht.DepartureViewRuns.view;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #3413 P12b lane A, the inbound seam of the topology listener (r3:201-206, r3:212, r2:157): the listener's FSM fact "seen entering
/// DEPARTING" is unreadable outside it, and the one public way to ask who may push to this node is `inboundSenders(DrainViewSource)`,
/// the view's head ORed with that private fact. QUEUED entries and plannedGone nodes are not accepted senders: a queued node has not
/// started, a plannedGone node has halted.
///
/// The pairs: the tripwire is [#today_theListenerExposesItsDepartingFact_asABooleanOfANodeId]; lane B enables the two real tests and
/// deletes it, and moves `DHTTopologyListenerDepartingTest#isDeparting_...` onto `inboundSenders`. The unstarted-head case is left
/// out on purpose [unverified: whether a head not yet started is accepted; the memo says "head"].
class DHTTopologyListenerInboundSendersTest {
    private static final NodeId LOCAL = new NodeId("local");
    private static final NodeId HEAD = new NodeId("head");
    private static final NodeId QUEUED = new NodeId("queued");
    private static final NodeId GONE = new NodeId("gone");
    private static final NodeId SEEN_DEPARTING = new NodeId("seen-departing");
    private static final NodeId STRANGER = new NodeId("stranger");
    private static final String INBOUND_SENDERS = "inboundSenders";
    private static final String SET_OF_NODE = "java.util.Set<" + NodeId.class.getName() + ">";
    private static final String PREDICATE_OF_NODE = "java.util.function.Predicate<" + NodeId.class.getName() + ">";

    /// TRIPWIRE for R7, R8: today the listener's departing fact is a public `boolean isDeparting(NodeId)`, read by
    /// `DhtDeparturePush.departingSenders`. When this goes red (`isDeparting` is gone and `inboundSenders` is the only member of its
    /// kind), enable both real tests and delete it.
    @Test
    void today_theListenerExposesItsDepartingFact_asABooleanOfANodeId() {
        assertThat(membersOfTheForbiddenKinds(DHTTopologyListener.class)).as("lane B: replace isDeparting by inboundSenders; enable R7, R8")
                                                                         .containsExactly("isDeparting");
    }

    /// CONTROL (enabled): the matcher flags exactly the three kinds the memo names, on a class whose members are known, so the real
    /// assertion below cannot pass by matching nothing.
    @Test
    void theMatcher_flagsASetOfNodeIds_aPredicateOfNodeIds_andABooleanOfANodeId_andNothingElse() {
        assertThat(membersOfTheForbiddenKinds(Probe.class)).containsExactly("aBoolean", "aPredicate", "aSet", "aSetParameter");
    }

    /// R7, r3:201-206: no public member other than `inboundSenders` takes or returns a `Set<NodeId>`, a `Predicate<NodeId>` or a
    /// boolean of a `NodeId`; `inboundSenders` itself exists (it returns a `Predicate<NodeId>`, so the matcher flags it).
    @Disabled("P12b lane B: enable once DHTTopologyListener.inboundSenders replaces isDeparting (r3:201-206)")
    @Test
    void theListener_exposesNothingButInboundSenders_ofTheForbiddenKinds() {
        assertThat(membersOfTheForbiddenKinds(DHTTopologyListener.class)).containsExactly(INBOUND_SENDERS);
    }

    /// R8, r3:212 + r2:157: accepted senders are the view's started head and the nodes the listener saw enter DEPARTING; read per
    /// call, so a later offer is honoured.
    @Disabled("P12b lane B: enable once DHTTopologyListener.inboundSenders replaces isDeparting (r3:212)")
    @Test
    void inboundSenders_acceptTheHeadAndTheSeenDeparting_andNoOneElse_readPerCall() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();

        List.of(LOCAL, HEAD, QUEUED, GONE, SEEN_DEPARTING, STRANGER).forEach(ring::addNode);
        var listener = DHTTopologyListener.dhtTopologyListener(dhtNode(LOCAL, memoryStorageEngine(), ring, DHTConfig.DEFAULT));
        var holder = holding(view(0, List.of(entry(HEAD, true), entry(QUEUED, false)), List.of(completed(GONE, 7L))));
        var accepts = inboundSenders(listener, holder);

        listener.onNodeDeparting(SEEN_DEPARTING);

        assertThat(accepts.test(HEAD)).as("the started head").isTrue();
        assertThat(accepts.test(SEEN_DEPARTING)).as("the FSM arm").isTrue();
        assertThat(accepts.test(QUEUED)).as("a queued entry has not started").isFalse();
        assertThat(accepts.test(GONE)).as("a plannedGone node has halted").isFalse();
        assertThat(accepts.test(STRANGER)).isFalse();

        holder.offer(view(1, List.of(entry(QUEUED, true)), List.of(completed(HEAD, 7L))));

        assertThat(accepts.test(QUEUED)).as("the view is read per call: the next head").isTrue();
        assertThat(accepts.test(HEAD)).as("the old head is plannedGone now").isFalse();
    }

    /// The public members of `type` that the memo's reflection red refuses: any that takes or returns a `Set<NodeId>` or a
    /// `Predicate<NodeId>`, and any `boolean` method with a `NodeId` parameter. Sorted names, so the assertion reads as a set.
    private static Set<String> membersOfTheForbiddenKinds(Class<?> type) {
        return new TreeSet<>(Arrays.stream(type.getDeclaredMethods())
                                   .filter(method -> Modifier.isPublic(method.getModifiers()))
                                   .filter(DHTTopologyListenerInboundSendersTest::isForbiddenKind)
                                   .map(Method::getName)
                                   .toList());
    }

    private static boolean isForbiddenKind(Method method) {
        var types = Arrays.stream(method.getGenericParameterTypes()).map(Type::getTypeName).toList();
        var returned = method.getGenericReturnType().getTypeName();
        var carriesAForbiddenCollection = types.contains(SET_OF_NODE) || types.contains(PREDICATE_OF_NODE)
                                          || returned.equals(SET_OF_NODE) || returned.equals(PREDICATE_OF_NODE);
        var isABooleanOfANodeId = method.getReturnType() == boolean.class && Arrays.asList(method.getParameterTypes()).contains(NodeId.class);

        return carriesAForbiddenCollection || isABooleanOfANodeId;
    }

    private static Predicate<NodeId> inboundSenders(DHTTopologyListener listener, DrainViewHolder holder) {
        try {
            return asNodePredicate(DHTTopologyListener.class.getMethod(INBOUND_SENDERS, DrainViewSource.class).invoke(listener, holder));
        } catch (NoSuchMethodException e) {
            throw new AssertionError("P12b lane B: DHTTopologyListener has no public inboundSenders(DrainViewSource) (r3:212)", e);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new AssertionError("inboundSenders failed", e);
        }
    }

    /// The reflective result as the predicate the memo names (`Predicate<NodeId>`): the cast is the one unchecked step of the test.
    @SuppressWarnings("unchecked")
    private static Predicate<NodeId> asNodePredicate(Object result) {
        return (Predicate<NodeId>) result;
    }

    /// Members of the three forbidden kinds and two that are not (a boolean without a NodeId, a void taking a NodeId).
    public static final class Probe {
        public Set<NodeId> aSet() {
            return Set.of();
        }

        public Predicate<NodeId> aPredicate() {
            return _ -> true;
        }

        public boolean aBoolean(NodeId node) {
            return node != null;
        }

        public void aSetParameter(Set<NodeId> nodes) {}

        public boolean notFlagged() {
            return true;
        }

        public void alsoNotFlagged(NodeId node) {}
    }
}
