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

import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;


/// Shared builders for the engine identity tests.
sealed interface IdentityFixtures {
    String ACCEPTED = "accepted";

    static Result<VoterId> seat(String node, long bootToken) {
        return NodeId.nodeId(node).flatMap(id -> VoterId.voterId(id, bootToken));
    }

    @SafeVarargs
    static Result<Roster> rosterOf(Result<VoterId>... seats) {
        return Result.allOf(seats).flatMap(Roster::roster);
    }

    /// A roster of `count` nodes n1..nCount, each with a distinct non-zero token.
    static Result<Roster> rosterOfSize(int count) {
        return Result.allOf(IntStream.rangeClosed(1, count).mapToObj(i -> seat("n" + i, i)).toList()).flatMap(Roster::roster);
    }

    static List<String> nodeNames(Roster roster) {
        return roster.seats()
                     .stream()
                     .map(voter -> voter.nodeId()
                                        .id())
                     .toList();
    }

    /// The refusal message of a result, or [#ACCEPTED] when it was accepted.
    static String refusal(Result<?> result) {
        return result.fold(Cause::message, _ -> ACCEPTED);
    }

    record unused() implements IdentityFixtures {}
}
