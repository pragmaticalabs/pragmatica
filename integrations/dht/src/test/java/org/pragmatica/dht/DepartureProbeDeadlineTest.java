/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.dht.DHTRebalancerTest.TimedSend;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.key;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.direct;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #3345 P3: a pre-exit probe answers within `resendAfter` AND before the attempts deadline, or it fails. With `resendAfter`
/// (1000 ms) longer than what is left of the window when the probe goes out, the probe's wait ends at the deadline; an answer
/// landing after the deadline (but within `resendAfter` of the probe) covers nothing: the close (after the deadline's own probe
/// round, here unanswered) still owes the key.
class DepartureProbeDeadlineTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long WINDOW_MS = 600;
    private static final long RESEND_MS = 1_000;

    @Test
    @Timeout(20)
    void preExitProbe_answeredAfterTheAttemptsDeadline_coversNothing() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        List.of(LOCAL, PEER_A).forEach(ring::addNode);
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);
        node.putLocal(key("late-probe"), value("payload")).await();
        var self = new AtomicReference<ScriptedNetwork>();
        var lateAnswerSent = new AtomicBoolean();
        var registry = new ConcurrentHashMap<String, DeparturePushRun.Page>();
        var network = ScriptedNetwork.scripted((index, sent) -> index == 0
                                                                ? Reply.ACK
                                                                : Reply.DROP);
        self.set(network);
        network.probesAnswer(probe -> lateAnswerSent.getAndSet(true)
                                      ? Reply.DROP
                                      : answerAfterRetired(self, registry, probe));
        var run = direct(node, network, WINDOW_MS, RESEND_MS, Set::of, new AtomicReference<>(), () -> false, registry);

        assertThat(lateAnswerSent).as("the pre-exit probe went out").isTrue();
        assertThat(run.report().owed()).as("a probe answer after the attempts deadline covers nothing").isEqualTo(1);
    }

    /// The probe is answered (ACK, from another thread) only once the run itself retired its page: the attempts deadline ended the probe's
    /// wait (the deadline timer fired, a consequence this test observes, not a duration it guesses) and the run took the page out of the
    /// registry that routes acks. The answer is by construction after the deadline, whatever the timer's lateness.
    private static Reply answerAfterRetired(AtomicReference<ScriptedNetwork> self,
                                            ConcurrentHashMap<String, DeparturePushRun.Page> registry,
                                            TimedSend probe) {
        CompletableFuture.runAsync(() -> deliverOnceRetired(self.get(), registry, probe));
        return Reply.DROP;
    }

    private static void deliverOnceRetired(ScriptedNetwork network,
                                           ConcurrentHashMap<String, DeparturePushRun.Page> registry,
                                           TimedSend probe) {
        EventWait.until(() -> !registry.containsKey(probe.response().requestId()));
        network.deliver(probe, Reply.ACK);
    }
}
