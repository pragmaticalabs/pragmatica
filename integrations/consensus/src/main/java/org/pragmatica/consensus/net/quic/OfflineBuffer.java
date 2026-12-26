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
package org.pragmatica.consensus.net.quic;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.pragmatica.consensus.net.quic.PeerState.Buffered;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.StreamType;


/// The frames of one peer's offline buffer, one queue per lane (#4801). `order` numbers the frames across lanes, so the oldest
/// frame of any set of lanes is found from the queue heads, without a walk over the frames of a lane that takes none.
///
/// Not thread-safe: [PeerState] owns it and guards it by the per-peer monitor.
final class OfflineBuffer {
    private record Entry(long order, Buffered frame) {}

    /// A lane with no frame has no queue.
    private final Map<StreamType, Deque<Entry>> lanes = new EnumMap<>(StreamType.class);
    private long nextOrder;
    private int size;

    int size() {
        return size;
    }

    /// The lanes with at least one frame.
    Set<StreamType> lanes() {
        var buffered = EnumSet.noneOf(StreamType.class);

        buffered.addAll(lanes.keySet());

        return buffered;
    }

    @Contract
    void add(Buffered frame) {
        lanes.computeIfAbsent(frame.message().streamType(),
                              _ -> new ArrayDeque<>())
             .offerLast(new Entry(nextOrder++, frame));
        size++;
    }

    /// Takes out the oldest frame among the lanes `takes` accepts.
    Option<Buffered> pollOldest(Predicate<StreamType> takes) {
        return Option.from(lanes.entrySet()
                                .stream()
                                .filter(lane -> takes.test(lane.getKey()))
                                .min(Comparator.comparingLong(lane -> lane.getValue()
                                                                          .peekFirst()
                                                                          .order()))
                                .map(Map.Entry::getKey)).map(this::pollLane);
    }

    private Buffered pollLane(StreamType lane) {
        var queue = lanes.get(lane);
        var frame = queue.pollFirst().frame();

        if (queue.isEmpty()) {
            lanes.remove(lane);
        }

        size--;

        return frame;
    }

    /// Takes out every frame `matches` accepts, oldest first.
    List<Buffered> removeIf(Predicate<Buffered> matches) {
        var removed = lanes.values()
                           .stream()
                           .flatMap(Deque::stream)
                           .filter(entry -> matches.test(entry.frame()))
                           .sorted(Comparator.comparingLong(Entry::order))
                           .map(Entry::frame)
                           .toList();

        lanes.values().forEach(queue -> queue.removeIf(entry -> matches.test(entry.frame())));
        lanes.values().removeIf(Deque::isEmpty);
        size -= removed.size();

        return removed;
    }

    @Contract
    void clear() {
        lanes.clear();
        size = 0;
    }
}
