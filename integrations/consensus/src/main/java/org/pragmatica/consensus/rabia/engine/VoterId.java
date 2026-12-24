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

import java.util.Comparator;
import java.util.Objects;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;


/// A voting seat: a node and the boot token of the incarnation that holds it.
///
/// A final class with a private constructor, not a record: a public record's canonical
/// constructor cannot be hidden, so `new VoterId(node, 0)` would skip the check. Here the factory is
/// the only way to build one, so every VoterId in existence carries a positive token.
public final class VoterId implements Comparable<VoterId> {
    private static final Comparator<VoterId> ORDER = Comparator.comparing(VoterId::nodeId).thenComparingLong(VoterId::bootToken);

    private final NodeId nodeId;
    private final long bootToken;

    private VoterId(NodeId nodeId, long bootToken) {
        this.nodeId = nodeId;
        this.bootToken = bootToken;
    }

    public static Result<VoterId> voterId(NodeId nodeId, long bootToken) {
        return Verify.ensure(bootToken, Verify.Is::positive, Error.NON_POSITIVE_BOOT_TOKEN).map(token -> new VoterId(nodeId,
                                                                                                                     token));
    }

    public NodeId nodeId() {
        return nodeId;
    }

    public long bootToken() {
        return bootToken;
    }

    @Override
    public int compareTo(VoterId other) {
        return ORDER.compare(this, other);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VoterId that
               && nodeId.equals(that.nodeId)
               && bootToken == that.bootToken;
    }

    @Override
    public int hashCode() {
        return Objects.hash(nodeId, bootToken);
    }

    @Override
    public String toString() {
        return "VoterId[" + nodeId.id() + ", " + bootToken + "]";
    }

    public enum Error implements Cause {
        NON_POSITIVE_BOOT_TOKEN("A voter boot token must be positive");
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
