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

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTRebalancerTest.EventRecorder;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.testing.ControlledTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.key;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// No exit attempt starts once the attempts deadline has passed, whether or not the deadline timer has run. The pre-exit probe is
/// never answered and `resendAfter` is longer than the window, so the probe's wait and the deadline timer fall due at the same
/// instant and the held clock runs either first. With the probe's wait first, time stands at the deadline with the run not yet
/// closing: an exit started there probes a page that is not sent, ends at once and starts the next one in the same call stack.
/// Repeated runs cover both orders.
class DepartureExitDeadlineTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long WINDOW_MS = 600;
    private static final long RESEND_MS = 1_000;
    private static final int RUNS = 40;
    /// Halts a run that keeps starting exits, so that it ends with a count instead of a stack overflow.
    private static final int RUNAWAY_EXITS = 20;

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @Test
    @Timeout(60)
    void attemptsDeadlineReached_beforeItsTimerRan_noFurtherExitStarts() {
        for (var attempt = 0; attempt < RUNS; attempt++) {
            runWithUnansweredProbe(attempt);
        }
    }

    private void runWithUnansweredProbe(int attempt) {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        List.of(LOCAL, PEER_A).forEach(ring::addNode);
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);

        node.putLocal(key("late-exit"), value("payload")).await();
        var network = ScriptedNetwork.scripted((_, _) -> Reply.ACK);

        network.probesAnswer(_ -> Reply.DROP);
        var handle = new AtomicReference<DeparturePushRun>();
        var run = departureRun(node, network, handle);
        var report = run.run();

        time.until(report::isResolved, ms(10_000));
        assertThat(run.exitAttempts()).as("exit attempts of run " + attempt).isEqualTo(1);
        assertThat(report.await().unwrap().owed()).as("the unprobed key stays owed").isEqualTo(1);
    }

    private static DeparturePushRun departureRun(DHTNode node,
                                                 ScriptedNetwork network,
                                                 AtomicReference<DeparturePushRun> handle) {
        var registry = new ConcurrentHashMap<String, DeparturePushRun.Page>();
        var tuning = new DeparturePushTuning(ms(RESEND_MS),
                                             ms(4 * RESEND_MS),
                                             DeparturePushTuning.DEFAULT.reportAfter(),
                                             ms(200));
        var t0 = Time.nanos();
        var window = DepartureWindow.departureWindow(t0 + ms(WINDOW_MS).nanos() + tuning.eventDeliveryWait().nanos(),
                                                     () -> runaway(handle));
        var run = DeparturePushRun.departurePushRun(node,
                                                    network,
                                                    registry,
                                                    1,
                                                    Set::of,
                                                    t0,
                                                    window,
                                                    tuning,
                                                    new EventRecorder(() -> {}));

        handle.set(run);
        network.ackVia(ack -> routeAck(registry, ack));

        return run;
    }

    private static boolean runaway(AtomicReference<DeparturePushRun> handle) {
        return option(handle.get()).filter(run -> run.exitAttempts() > RUNAWAY_EXITS)
                     .isPresent();
    }

    private static void routeAck(ConcurrentHashMap<String, DeparturePushRun.Page> registry,
                                 DHTMessage.MigrationDataAck ack) {
        option(registry.get(ack.requestId())).onPresent(page -> page.onAck(ack));
    }

    private static TimeSpan ms(long millis) {
        return timeSpan(millis).millis();
    }
}
