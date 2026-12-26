// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.replication;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The INFO line for a committed change of a stream partition ownership record. Only the node that proposed the write
/// logs it, once the applier accepted it, so a change appears once and not on every replica that applies it.
public sealed interface OwnershipChangeLog {
    Logger LOG = LoggerFactory.getLogger(OwnershipChangeLog.class);

    record unused() implements OwnershipChangeLog {}

    /// The members a leader saw when it computed a write: those live, and those of them that may own the partition.
    record LeaderView(List<NodeId> live, List<NodeId> hosting) {
        public static LeaderView leaderView(List<NodeId> live, List<NodeId> hosting) {
            return new LeaderView(List.copyOf(live), List.copyOf(hosting));
        }

        boolean ownerLive(NodeId owner) {
            return live.contains(owner) && hosting.contains(owner);
        }
    }

    /// A proposed ownership write; `leaderView` is none for a write the partition's owner computed.
    record Proposal(KVCommand<AetherKey> command, Option<LeaderView> leaderView) {
        public static Proposal leaderComputed(KVCommand<AetherKey> command, LeaderView view) {
            return new Proposal(command, Option.some(view));
        }

        public static Proposal ownerComputed(KVCommand<AetherKey> command) {
            return new Proposal(command, Option.none());
        }
    }

    static List<Proposal> ownerComputed(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .map(Proposal::ownerComputed)
                       .toList();
    }

    /// `applied`, the outcome of applying the commands of `proposals`, with each accepted change logged.
    static Promise<List<Object>> logged(Promise<List<Object>> applied, List<Proposal> proposals) {
        return applied.withSuccess(results -> logAccepted(proposals, acceptedIds(results)));
    }

    private static Set<String> acceptedIds(List<Object> results) {
        return results.stream()
                      .filter(KVCommand.TransactionResult.class::isInstance)
                      .map(KVCommand.TransactionResult.class::cast)
                      .filter(KVCommand.TransactionResult::accepted)
                      .map(KVCommand.TransactionResult::transactionId)
                      .collect(Collectors.toSet());
    }

    @Contract
    private static void logAccepted(List<Proposal> proposals, Set<String> accepted) {
        proposals.forEach(proposal -> logAccepted(proposal, accepted));
    }

    @Contract
    private static void logAccepted(Proposal proposal, Set<String> accepted) {
        if (proposal.command() instanceof KVCommand.LeaderTransaction<?, ?> transaction && accepted.contains(transaction.transactionId())) {
            transaction.mutations().forEach(mutation -> logChange(mutation, proposal.leaderView()));
        }
    }

    @Contract
    private static void logChange(KVCommand.Mutation<?, ?> mutation, Option<LeaderView> view) {
        if (mutation.key() instanceof StreamPartitionOwnershipKey key) {
            var previous = mutation.expected().map(StreamPartitionOwnershipValue.class::cast);

            mutation.replacement()
                    .map(StreamPartitionOwnershipValue.class::cast)
                    .filter(next -> !previous.equals(Option.some(next)))
                    .onPresent(next -> log(key, previous, next, view));
        }
    }

    @Contract
    private static void log(StreamPartitionOwnershipKey key,
                            Option<StreamPartitionOwnershipValue> previous,
                            StreamPartitionOwnershipValue next,
                            Option<LeaderView> view) {
        LOG.info("Stream ownership committed: stream={} partition={} owner={}->{} isr={}->{} fenced={}->{} isrVersion={} reason={} leaderView={}",
                 key.streamName(),
                 key.partition(),
                 previous.map(value -> value.owner()
                                            .id()).or("none"),
                 next.owner().id(),
                 previous.map(value -> ids(value.isr())).or("none"),
                 ids(next.isr()),
                 previous.map(value -> ids(value.fenced())).or("none"),
                 ids(next.fenced()),
                 next.isrVersion(),
                 previous.map(current -> reason(current, next, view)).or("first record"),
                 view.map(seen -> ids(seen.live())).or("none (computed by the owner)"));
    }

    private static String ids(List<NodeId> nodes) {
        return nodes.stream()
                    .map(NodeId::id)
                    .collect(Collectors.joining(",", "[", "]"));
    }

    private static String reason(StreamPartitionOwnershipValue current,
                                 StreamPartitionOwnershipValue next,
                                 Option<LeaderView> view) {
        if (!current.owner().equals(next.owner())) {
            return view.filter(seen -> seen.ownerLive(current.owner()))
                       .isPresent()
                   ? "planned move"
                   : "failover";
        }

        if (current.failoverRefused() != next.failoverRefused()) {
            return next.failoverRefused()
                   ? "failover refused"
                   : "refused owner back";
        }

        return isrReason(current, next);
    }

    private static String isrReason(StreamPartitionOwnershipValue current, StreamPartitionOwnershipValue next) {
        var removed = !next.isr().containsAll(current.isr());
        var added = !current.isr().containsAll(next.isr());

        if (removed && added) {
            return "shrink and expand";
        }

        if (removed) {
            return "shrink";
        }

        if (added) {
            return "expand";
        }

        if (!current.fenced().equals(next.fenced())) {
            return "fenced member back";
        }

        return current.epochStarts()
                      .equals(next.epochStarts())
               ? "isr reorder"
               : "epoch start";
    }
}
