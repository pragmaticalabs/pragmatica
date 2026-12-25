// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Publisher;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;


/// The slice class of [EmberMinorityRunsNoSliceWorkTest]: one method per kind of work, each of which records that it started. Resolved from the
/// test classpath, as [WorkerConsumerFactory] is, so every node of the test shares the statics here and the test reads them.
///
/// A record names the instance, not the node, because a slice is not told its node. The test asks each node for its instance ([#WHO]).
public final class MinorityWorkFactory {
    /// How long one stream event is held, so a partition's backlog lasts through the cut.
    static final TimeSpan EVENT_HOLD = TimeSpan.timeSpan(500).millis();
    static final String TOPIC_SECTION = "minoritytopic";
    static final MethodName WHO = methodNamed("who");

    static final TypeToken<String> TEXT = new TypeToken<>() {};

    private static final TypeToken<Unit> UNIT = new TypeToken<>() {};

    private static final AtomicInteger INSTANCES = new AtomicInteger();
    private static final Queue<Run> RUNS = new ConcurrentLinkedQueue<>();
    private static final Map<String, Publisher<String>> PUBLISHERS = new ConcurrentHashMap<>();

    /// The kinds of work, each with the slice method that does it.
    enum Work {
        STREAM_EVENT("onStreamEvent"),
        TOPIC_MESSAGE("onTopicMessage"),
        EVERY_NODE_TASK("everyNodeTask"),
        LEADER_TASK("leaderTask"),
        LOCAL_CALL("localCall");
        private final MethodName method;
        Work(String method) {
            this.method = methodNamed(method);
        }
        MethodName method() {
            return method;
        }
    }

    /// One start of a slice method. `input` is the event, the message or the call argument, and empty for a task.
    record Run(Work work, String instance, String input, long atNs) {
        static Run run(Work work, String instance, String input) {
            return new Run(work, instance, input, System.nanoTime());
        }
    }

    private record WorkSlice(List<SliceMethod<?, ?>> methods) implements Slice {
        static Slice workSlice(List<SliceMethod<?, ?>> methods) {
            return new WorkSlice(methods);
        }
    }

    private MinorityWorkFactory() {}

    public static Promise<Slice> minorityWorkSlice(SliceCreationContext context) {
        var instance = "i" + INSTANCES.incrementAndGet();

        return publisher(context).onSuccess(publisher -> PUBLISHERS.put(instance, publisher))
                        .flatMap(_ -> sliceOf(instance).async());
    }

    @Contract
    static void reset() {
        RUNS.clear();
        PUBLISHERS.clear();
    }

    static List<Run> runs() {
        return List.copyOf(RUNS);
    }

    static Publisher<String> publisherOf(String instance) {
        return PUBLISHERS.get(instance);
    }

    @SuppressWarnings("unchecked")
    private static Promise<Publisher<String>> publisher(SliceCreationContext context) {
        return context.resources()
                      .provide(Publisher.class, TOPIC_SECTION)
                      .map(publisher -> (Publisher<String>) publisher);
    }

    private static Result<Slice> sliceOf(String instance) {
        return Result.all(SliceMethod.sliceMethod(WHO,
                                                  (String _) -> Promise.success(instance),
                                                  TEXT,
                                                  TEXT),
                          SliceMethod.sliceMethod(Work.STREAM_EVENT.method(),
                                                  (String event) -> held(instance, event),
                                                  UNIT,
                                                  TEXT),
                          SliceMethod.sliceMethod(Work.TOPIC_MESSAGE.method(),
                                                  (String text) -> ran(Work.TOPIC_MESSAGE, instance, text),
                                                  UNIT,
                                                  TEXT),
                          SliceMethod.sliceMethod(Work.EVERY_NODE_TASK.method(),
                                                  (Unit _) -> ran(Work.EVERY_NODE_TASK, instance, ""),
                                                  UNIT,
                                                  UNIT),
                          SliceMethod.sliceMethod(Work.LEADER_TASK.method(),
                                                  (Unit _) -> ran(Work.LEADER_TASK, instance, ""),
                                                  UNIT,
                                                  UNIT),
                          SliceMethod.sliceMethod(Work.LOCAL_CALL.method(),
                                                  (String text) -> ran(Work.LOCAL_CALL, instance, text),
                                                  UNIT,
                                                  TEXT))
                     .map((who, stream, topic, everyNode, leader, call) -> WorkSlice.workSlice(List.of(who,
                                                                                                       stream,
                                                                                                       topic,
                                                                                                       everyNode,
                                                                                                       leader,
                                                                                                       call)));
    }

    private static Promise<Unit> held(String instance, String event) {
        RUNS.add(Run.run(Work.STREAM_EVENT, instance, event));
        Supplier<Result<Unit>> done = Result::unitResult;

        return Promise.promise(EVENT_HOLD, done);
    }

    private static Promise<Unit> ran(Work work, String instance, String input) {
        RUNS.add(Run.run(work, instance, input));

        return Promise.unitPromise();
    }

    private static MethodName methodNamed(String name) {
        return MethodName.methodName(name).unwrap();
    }
}
