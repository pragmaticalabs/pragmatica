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
package org.pragmatica.consensus.rabia.engine;

import java.util.Collection;
import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;


/// The voting seats of one VoterConfiguration, in canonical order.
///
/// A final class with a private constructor: the factory is the only way to build one.
/// The factory reads the caller's collection exactly once, into an immutable snapshot; the checks and the
/// stored seats both come from that snapshot.
public final class Roster {
    private final List<VoterId> seats;

    private Roster(List<VoterId> seats) {
        this.seats = seats;
    }

    public static Result<Roster> roster(Collection<VoterId> seats) {
        return Verify.ensure(List.copyOf(seats),
                             Roster::hasSeats,
                             Error.EMPTY_ROSTER)
                     .filter(Error.DUPLICATE_NODE_ID, Roster::onePerNode)
                     .map(Roster::canonical)
                     .map(Roster::new);
    }

    public List<VoterId> seats() {
        return seats;
    }

    public boolean contains(VoterId voter) {
        return seats.contains(voter);
    }

    /// floor(|roster| / 2) + 1.
    public int quorum() {
        return seats.size() / 2 + 1;
    }

    /// |roster| - quorum + 1.
    public int fPlusOne() {
        return seats.size() - quorum() + 1;
    }

    private static boolean hasSeats(Collection<VoterId> seats) {
        return ! seats.isEmpty();
    }

    private static boolean onePerNode(Collection<VoterId> seats) {
        return seats.stream()
                    .map(VoterId::nodeId)
                    .distinct()
                    .count() == seats.size();
    }

    private static List<VoterId> canonical(Collection<VoterId> seats) {
        return seats.stream()
                    .sorted()
                    .toList();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Roster that && seats.equals(that.seats);
    }

    @Override
    public int hashCode() {
        return seats.hashCode();
    }

    @Override
    public String toString() {
        return "Roster" + seats;
    }

    public enum Error implements Cause {
        EMPTY_ROSTER("A roster must hold at least one voter"),
        DUPLICATE_NODE_ID("A roster must hold at most one boot token per node");
        private final String message;
        Error(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
